package com.buddyapps.majictile;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The sighting log: where each tracker was heard, newest first, grouped by day. Tapping an entry
 * opens that spot on the in-app map.
 */
public class HistoryActivity extends Activity {

    private String uuid = "";
    private String name = "";
    private LinearLayout list;
    private ScrollView scroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        uuid = getIntent().getStringExtra("uuid");
        if (uuid == null) uuid = "";
        name = getIntent().getStringExtra("name");
        if (name == null) name = "";

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF10141A);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(20), dp(20), dp(20), dp(24));
        scroll.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        setContentView(scroll);

        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // the map screen fills in addresses it had to look up
        if (list.getChildCount() > 0) render();
    }

    private void render() {
        list.removeAllViews();

        Button back = new Button(this);
        back.setText("\u2039 Back");
        back.setOnClickListener(v -> finish());
        list.addView(back);

        TextView title = new TextView(this);
        title.setText(uuid.isEmpty() ? "Location history" : name + " history");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(null, Typeface.BOLD);
        list.addView(title, marginTop(10));

        TextView sub = new TextView(this);
        sub.setText("Saved in this app only \u00b7 last 600 sightings");
        sub.setTextColor(0xFF8FA0B5);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        list.addView(sub, marginTop(4));

        List<History.Entry> entries = History.recent(this, uuid, 600);
        if (entries.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("No sightings yet. Majic Tile saves a spot when it hears a tracker while you "
                    + "use the app or the left-behind watch runs, at most every ten minutes.");
            none.setTextColor(0xFF8FA0B5);
            none.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            list.addView(none, marginTop(20));
            return;
        }

        SimpleDateFormat day = new SimpleDateFormat("EEEE d MMMM", Locale.getDefault());
        SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.getDefault());
        String lastDay = "";
        for (History.Entry e : entries) {
            String d = day.format(new Date(e.t));
            if (!d.equals(lastDay)) {
                lastDay = d;
                TextView header = new TextView(this);
                header.setText(d);
                header.setTextColor(0xFF7FD1AE);
                header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                header.setLetterSpacing(0.08f);
                list.addView(header, marginTop(20));
            }
            list.addView(row(e, clock.format(new Date(e.t))), marginTop(8));
        }

        Button clear = new Button(this);
        clear.setText(uuid.isEmpty() ? "Clear all history" : "Clear this history");
        clear.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Clear history?")
                .setMessage("The saved sightings are deleted. This cannot be undone.")
                .setPositiveButton("Clear", (dlg, w) -> {
                    History.clear(this, uuid);
                    render();
                    Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show());
        list.addView(clear, marginTop(24));
    }

    private LinearLayout row(History.Entry e, String clock) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1A222C);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), 0x22FFFFFF);
        row.setBackground(bg);
        row.setClickable(true);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView head = new TextView(this);
        head.setText((e.name.isEmpty() ? "Tile" : e.name) + " \u00b7 " + clock);
        head.setTextColor(Color.WHITE);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        head.setTypeface(null, Typeface.BOLD);
        texts.addView(head);

        TextView place = new TextView(this);
        place.setText(e.where());
        place.setTextColor(0xFF8FA0B5);
        place.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        place.setMaxLines(2);
        texts.addView(place);

        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (e.hasSpot()) {
            TextView chevron = new TextView(this);
            chevron.setText("\u203a");
            chevron.setTextColor(0xFF5D6B7D);
            chevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            row.addView(chevron);

            row.setOnClickListener(v -> startActivity(Places.mapIntent(this, e.uuid,
                    TextUtils.isEmpty(e.name) ? "Tile" : e.name, e.t, e.lat, e.lon, e.addr)));
        } else {
            row.setClickable(false);
        }
        return row;
    }

    private LinearLayout.LayoutParams marginTop(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(px);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
