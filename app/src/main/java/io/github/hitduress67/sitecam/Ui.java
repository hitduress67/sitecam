package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.graphics.Color;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Shared dark-UI helpers for the programmatic-UI activities. */
final class Ui {
    static final int BG = Color.rgb(0x11, 0x13, 0x16);
    static final int CARD = Color.rgb(0x1C, 0x20, 0x26);
    static final int TEXT = Color.rgb(0xEC, 0xEE, 0xF1);
    static final int MUTED = Color.rgb(0x9A, 0xA3, 0xAF);
    static final int ACCENT = Color.rgb(0xE0, 0x8A, 0x3C);

    private Ui() {}

    static int dp(Activity a, int value) {
        return Math.round(value * a.getResources().getDisplayMetrics().density);
    }

    static TextView text(Activity a, String s, float sp, int color) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, 6, 0, 6);
        return t;
    }

    static Button button(Activity a, String label, View.OnClickListener onClick) {
        Button b = new Button(a);
        b.setText(label);
        b.setTextColor(TEXT);
        b.setBackgroundColor(CARD);
        b.setMinHeight(dp(a, 48));
        b.setContentDescription(label);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 8, 0, 8);
        b.setLayoutParams(lp);
        return b;
    }

    static EditText field(Activity a, LinearLayout form, String hint, String value) {
        EditText input = new EditText(a);
        input.setHint(hint);
        input.setText(value == null ? "" : value);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setMinHeight(dp(a, 48));
        input.setContentDescription(hint);
        form.addView(input);
        return input;
    }
}
