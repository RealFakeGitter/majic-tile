package com.buddyapps.majictile;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The "it's ringing" screen: big Found it button, shown full screen when the phone starts ringing
 * (from the app or from a Tile button press), so the ring can be stopped right there.
 */
public class RingActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        if (getIntent() != null && getIntent().getBooleanExtra("stop", false)) {
            PhoneRinger.get(this).stop();
            finish();
            return;
        }
        // also reachable as a deep link: am start -n .../.RingActivity --ez ring true
        if (getIntent() != null && getIntent().getBooleanExtra("ring", false)) {
            PhoneRinger.get(this).start(5 * 60_000L);
        }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(28), dp(80), dp(28), dp(28));
        box.setBackgroundColor(0xFF10141A);

        TextView title = new TextView(this);
        title.setText("Your phone is ringing");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        box.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Found it? Stop the ring.");
        sub.setTextColor(0xFF8FA0B5);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(8);
        box.addView(sub, subLp);

        Button found = new Button(this);
        found.setText("Found it");
        found.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        found.setOnClickListener(v -> {
            PhoneRinger.get(this).stop();
            finish();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(96));
        lp.topMargin = dp(48);
        box.addView(found, lp);

        TextView hint = new TextView(this);
        hint.setText("The ring stops by itself after five minutes.");
        hint.setTextColor(0xFF5D6B7D);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(16);
        box.addView(hint, hintLp);

        setContentView(box);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!PhoneRinger.ringing) finish();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
