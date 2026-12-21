package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.widget.Toast;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * First-run welcome, shown once and replayable from Settings.
 * Three swipe-free pages (tap Next): capture, upload to your own
 * server, reports &amp; checklists. Skipping is always allowed and
 * everything works offline without a server.
 */
final class Onboarding {
    private Onboarding() {}

    private static final String[] TITLES = {
            "Capture the job as you go",
            "Back up to your own server",
            "Reports & checklists",
    };
    private static final String[] BODIES = {
            "Make a project for each job, then tap the amber camera "
                    + "button in the middle at the bottom to take "
                    + "photos and video. Each one is stamped with "
                    + "the time and place. No signal needed — "
                    + "everything stays on this phone.",
            "Optional, and you can do it later. There is no SiteCam "
                    + "account or subscription: connect a server you "
                    + "already own (Nextcloud and similar) and photos "
                    + "back up there automatically. Until then, "
                    + "everything simply stays on this phone.",
            "Open a project to tick off its checklist, fill in "
                    + "forms and make a report for your client. The "
                    + "buttons at the bottom — Projects, Activity, "
                    + "Camera, Reports and More — are always there, "
                    + "wherever you are in the app.",
    };

    /**
     * Show the tour. {@code onSetUpServer} (nullable) runs when the
     * user picks server setup on the last page; finishing or
     * skipping either way marks onboarding done.
     */
    static void show(Activity activity, Runnable onSetUpServer) {
        show(activity, onSetUpServer, false);
    }

    /** Replay from Settings: always starts at page one. */
    static void showReplay(Activity activity, Runnable onSetUpServer) {
        show(activity, onSetUpServer, true);
    }

    private static void show(Activity activity, Runnable onSetUpServer,
                             boolean replay) {
        show(activity, onSetUpServer, replay, null);
    }

    /** {@code onFinished} runs however the tour ends (skip too). */
    static void show(Activity activity, Runnable onSetUpServer,
                     Runnable onFinished) {
        show(activity, onSetUpServer, false, onFinished);
    }

    private static void show(Activity activity, Runnable onSetUpServer,
                             boolean replay, Runnable onFinished) {
        if (activity == null || activity.isFinishing()
                || activity.isDestroyed()) {
            if (onFinished != null) onFinished.run();
            return;
        }
        new Tour(activity, onSetUpServer, replay, onFinished).show();
    }

    private static final class Tour {
        private final Activity activity;
        private final Runnable onSetUpServer;
        private final Dialog dialog;
        private final IllustrationView illustration;
        private final TextView stepLabel;
        private final TextView title;
        private final TextView body;
        private final LinearLayout dots;
        private final Button primary;
        private final Button secondary;
        private int page;
        private final boolean replay;
        private final Runnable onFinished;

        Tour(Activity activity, Runnable onSetUpServer, boolean replay,
             Runnable onFinished) {
            this.activity = activity;
            this.onSetUpServer = onSetUpServer;
            this.replay = replay;
            this.onFinished = onFinished;
            // First run resumes where process death interrupted it;
            // a replay always starts from the beginning.
            page = replay ? 0 : Math.min(TITLES.length - 1,
                    AppSettings.onboardingPage(activity));
            dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCancelable(false);
            // Back steps to the previous page; on page one it skips
            // the tour instead of doing nothing.
            dialog.setOnKeyListener((d, keyCode, event) -> {
                if (keyCode == KeyEvent.KEYCODE_BACK
                        && event.getAction() == KeyEvent.ACTION_UP) {
                    if (page > 0) {
                        page--;
                        render();
                    } else {
                        finish(false);
                    }
                    return true;
                }
                return false;
            });

            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Ui.BG);
            root.setPadding(Ui.dp(activity, 24), Ui.dp(activity, 16),
                    Ui.dp(activity, 24), Ui.dp(activity, 24));

            LinearLayout top = new LinearLayout(activity);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            SpannableString wordmarkText =
                    new SpannableString("● SiteCam");
            wordmarkText.setSpan(new ForegroundColorSpan(Ui.AMBER),
                    0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            TextView wordmark = Ui.text(activity, "", 20, Ui.NAVY);
            wordmark.setText(wordmarkText);
            wordmark.setContentDescription("SiteCam");
            wordmark.setTypeface(
                    Typeface.create("sans-serif-medium", Typeface.BOLD));
            top.addView(wordmark, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            Button skip = new Button(activity);
            skip.setText(replay ? "Close" : "Skip");
            skip.setAllCaps(false);
            skip.setTextSize(16);
            skip.setTextColor(Ui.ACCENT);
            skip.setBackground(Ui.ripple(activity, Ui.BG, 24,
                    Color.TRANSPARENT, 0));
            skip.setMinHeight(Ui.dp(activity, 48));
            skip.setMinWidth(Ui.dp(activity, 64));
            skip.setContentDescription(replay
                    ? "Close the welcome tour"
                    : "Skip the welcome tour");
            skip.setOnClickListener(v -> finish(false));
            top.addView(skip);
            root.addView(top);

            ScrollView scroll = new ScrollView(activity);
            LinearLayout content = new LinearLayout(activity);
            content.setOrientation(LinearLayout.VERTICAL);
            content.setGravity(Gravity.CENTER_HORIZONTAL);
            content.setPadding(0, Ui.dp(activity, 16), 0, Ui.dp(activity, 8));

            illustration = new IllustrationView(activity);
            illustration.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(
                    Ui.dp(activity, 220), Ui.dp(activity, 220));
            artLp.gravity = Gravity.CENTER_HORIZONTAL;
            illustration.setLayoutParams(artLp);
            content.addView(illustration);

            stepLabel = Ui.text(activity, "", 14, Ui.ACCENT);
            stepLabel.setGravity(Gravity.CENTER);
            stepLabel.setTypeface(
                    Typeface.create("sans-serif-medium", Typeface.BOLD));
            content.addView(stepLabel);
            title = Ui.text(activity, "", 28, Ui.NAVY);
            title.setTypeface(
                    Typeface.create("sans-serif-medium", Typeface.BOLD));
            title.setGravity(Gravity.CENTER);
            title.setPadding(0, Ui.dp(activity, 24), 0, Ui.dp(activity, 8));
            content.addView(title);

            body = Ui.text(activity, "", 16, Ui.MUTED);
            body.setGravity(Gravity.CENTER);
            body.setLineSpacing(0f, 1.3f);
            content.addView(body);
            scroll.addView(content);
            root.addView(scroll, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

            dots = new LinearLayout(activity);
            dots.setOrientation(LinearLayout.HORIZONTAL);
            dots.setGravity(Gravity.CENTER);
            dots.setPadding(0, Ui.dp(activity, 8), 0, Ui.dp(activity, 16));
            root.addView(dots);

            primary = Ui.primaryButton(activity, "Next", v -> {
                if (page < TITLES.length - 1) {
                    page++;
                    render();
                } else {
                    finish(false);
                }
            });
            root.addView(primary);

            // One secondary slot, always the same height so the
            // primary button never jumps between pages: empty on
            // page one, Back on page two, server setup at the end.
            secondary = Ui.button(activity, "Back", v -> {
                if (page == TITLES.length - 1) {
                    finish(true);
                } else if (page > 0) {
                    page--;
                    render();
                }
            });
            root.addView(secondary);

            dialog.setContentView(root);
            Window window = dialog.getWindow();
            if (window != null) {
                window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
                window.setBackgroundDrawableResource(
                        android.R.color.transparent);
                window.setStatusBarColor(Ui.BG);
                window.setNavigationBarColor(Ui.BG);
            }
            render();
        }

        void show() {
            dialog.show();
        }

        private void render() {
            boolean last = page == TITLES.length - 1;
            illustration.setPage(page);
            stepLabel.setText("Step " + (page + 1) + " of "
                    + TITLES.length);
            title.setText(TITLES[page]);
            body.setText(BODIES[page]);
            primary.setText(last
                    ? (replay ? "Done" : "Get started — my projects")
                    : "Next");
            primary.setContentDescription(last
                    ? (replay ? "Done" : "Get started") : "Next page");
            // Server setup is offered on the last page. With no
            // callback (replay without a route) tapping it explains
            // where setup lives instead of silently doing nothing.
            // INVISIBLE (not GONE) on page one keeps Next in the
            // same place on every page.
            secondary.setText(last ? "Set up my server" : "Back");
            secondary.setContentDescription(last
                    ? "Set up my server" : "Back to the previous page");
            secondary.setVisibility(page == 0
                    ? View.INVISIBLE : View.VISIBLE);
            if (dialog.isShowing()) {
                title.announceForAccessibility(
                        "Step " + (page + 1) + " of " + TITLES.length
                                + ": " + TITLES[page]);
            }
            if (!replay) AppSettings.setOnboardingPage(activity, page);
            dots.removeAllViews();
            // Decorative: the "Step n of 3" label above says this.
            dots.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            for (int i = 0; i < TITLES.length; i++) {
                View dot = new View(activity);
                dot.setBackground(Ui.rounded(activity,
                        i == page ? Ui.ACCENT : Ui.DIVIDER, 4));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        Ui.dp(activity, i == page ? 24 : 8),
                        Ui.dp(activity, 8));
                lp.setMargins(Ui.dp(activity, 4), 0, Ui.dp(activity, 4), 0);
                dot.setLayoutParams(lp);
                dots.addView(dot);
            }
        }

        private void finish(boolean setUpServer) {
            AppSettings.setOnboardingDone(activity);
            dialog.dismiss();
            if (!setUpServer) {
                if (onFinished != null) onFinished.run();
                return;
            }
            if (onSetUpServer != null) {
                onSetUpServer.run();
            } else {
                Toast.makeText(activity,
                        "Set up your server any time in More > Server "
                                + "settings (admin only). Captures work "
                                + "offline until then.",
                        Toast.LENGTH_LONG).show();
            }
            if (onFinished != null) onFinished.run();
        }
    }

    /**
     * Simple original line-and-shape illustrations, drawn in code:
     * a camera, a server with an upload arrow, and a report page
     * with checklist ticks, each on a pale circle.
     */
    private static final class IllustrationView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int page;

        IllustrationView(Context context) {
            super(context);
        }

        void setPage(int page) {
            this.page = page;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float cx = w / 2f;
            float cy = h / 2f;
            float r = Math.min(w, h) / 2f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(page == 1 ? Ui.AMBER_SOFT : Ui.ACCENT_SOFT);
            canvas.drawCircle(cx, cy, r, paint);
            if (page == 0) drawCamera(canvas, cx, cy, r);
            else if (page == 1) drawServer(canvas, cx, cy, r);
            else drawReport(canvas, cx, cy, r);
        }

        private void drawCamera(Canvas canvas, float cx, float cy, float r) {
            float bw = r * 1.25f;
            float bh = r * 0.9f;
            // Top bump + shutter button.
            paint.setColor(Ui.NAVY);
            canvas.drawRoundRect(new RectF(cx - bw * 0.22f, cy - bh * 0.68f,
                    cx + bw * 0.22f, cy - bh * 0.42f), r * 0.08f, r * 0.08f, paint);
            canvas.drawCircle(cx + bw * 0.38f, cy - bh * 0.58f, r * 0.07f, paint);
            // Body in the amber of the camera logo/button.
            paint.setColor(Ui.AMBER);
            canvas.drawRoundRect(new RectF(cx - bw / 2, cy - bh / 2,
                    cx + bw / 2, cy + bh / 2), r * 0.14f, r * 0.14f, paint);
            // Lens rings.
            paint.setColor(Color.WHITE);
            canvas.drawCircle(cx, cy, r * 0.34f, paint);
            paint.setColor(Ui.NAVY);
            canvas.drawCircle(cx, cy, r * 0.25f, paint);
            paint.setColor(Ui.ACCENT);
            canvas.drawCircle(cx, cy, r * 0.14f, paint);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(cx - r * 0.05f, cy - r * 0.05f, r * 0.045f, paint);
            // Stamp strip under the camera.
            paint.setColor(Ui.NAVY);
            canvas.drawRoundRect(new RectF(cx - bw * 0.42f, cy + bh * 0.62f,
                    cx + bw * 0.42f, cy + bh * 0.62f + r * 0.09f),
                    r * 0.045f, r * 0.045f, paint);
        }

        private void drawServer(Canvas canvas, float cx, float cy, float r) {
            float bw = r * 1.1f;
            float bh = r * 0.42f;
            for (int i = 0; i < 2; i++) {
                float top = cy - bh * 0.15f + i * (bh + r * 0.12f);
                paint.setColor(i == 0 ? Ui.NAVY : Ui.ACCENT);
                canvas.drawRoundRect(new RectF(cx - bw / 2, top,
                        cx + bw / 2, top + bh), r * 0.1f, r * 0.1f, paint);
                paint.setColor(Color.WHITE);
                canvas.drawCircle(cx - bw * 0.36f, top + bh / 2, r * 0.055f, paint);
                canvas.drawRoundRect(new RectF(cx - bw * 0.22f,
                        top + bh / 2 - r * 0.03f, cx + bw * 0.36f,
                        top + bh / 2 + r * 0.03f), r * 0.03f, r * 0.03f, paint);
            }
            // Upload arrow above the stack.
            paint.setColor(Ui.AMBER);
            float ay = cy - bh * 0.15f - r * 0.18f;
            canvas.drawRoundRect(new RectF(cx - r * 0.06f, ay - r * 0.28f,
                    cx + r * 0.06f, ay), r * 0.05f, r * 0.05f, paint);
            android.graphics.Path head = new android.graphics.Path();
            head.moveTo(cx - r * 0.2f, ay - r * 0.24f);
            head.lineTo(cx + r * 0.2f, ay - r * 0.24f);
            head.lineTo(cx, ay - r * 0.48f);
            head.close();
            canvas.drawPath(head, paint);
        }

        private void drawReport(Canvas canvas, float cx, float cy, float r) {
            float bw = r * 1.0f;
            float bh = r * 1.3f;
            paint.setColor(Color.WHITE);
            canvas.drawRoundRect(new RectF(cx - bw / 2, cy - bh / 2,
                    cx + bw / 2, cy + bh / 2), r * 0.1f, r * 0.1f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(r * 0.035f);
            paint.setColor(Ui.DIVIDER);
            canvas.drawRoundRect(new RectF(cx - bw / 2, cy - bh / 2,
                    cx + bw / 2, cy + bh / 2), r * 0.1f, r * 0.1f, paint);
            paint.setStyle(Paint.Style.FILL);
            // Header bar.
            paint.setColor(Ui.ACCENT);
            canvas.drawRoundRect(new RectF(cx - bw * 0.36f, cy - bh * 0.38f,
                    cx + bw * 0.1f, cy - bh * 0.38f + r * 0.11f),
                    r * 0.05f, r * 0.05f, paint);
            // Checklist rows: tick in a circle + text line.
            for (int i = 0; i < 3; i++) {
                float y = cy - bh * 0.12f + i * r * 0.34f;
                paint.setColor(i == 2 ? Ui.DIVIDER : Ui.AMBER);
                canvas.drawCircle(cx - bw * 0.32f, y, r * 0.11f, paint);
                if (i < 2) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(r * 0.045f);
                    paint.setStrokeCap(Paint.Cap.ROUND);
                    paint.setColor(Color.WHITE);
                    canvas.drawLine(cx - bw * 0.32f - r * 0.055f, y,
                            cx - bw * 0.32f - r * 0.01f, y + r * 0.05f, paint);
                    canvas.drawLine(cx - bw * 0.32f - r * 0.01f, y + r * 0.05f,
                            cx - bw * 0.32f + r * 0.065f, y - r * 0.055f, paint);
                    paint.setStyle(Paint.Style.FILL);
                }
                paint.setColor(Ui.DIVIDER);
                canvas.drawRoundRect(new RectF(cx - bw * 0.14f, y - r * 0.04f,
                        cx + bw * (i == 1 ? 0.2f : 0.36f), y + r * 0.04f),
                        r * 0.04f, r * 0.04f, paint);
            }
        }
    }
}
