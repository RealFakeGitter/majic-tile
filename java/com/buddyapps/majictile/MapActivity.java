package com.buddyapps.majictile;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * A full-screen map of one sighting: pinch, drag and zoom, the street address when it can be
 * looked up, and a button for the real maps app. Used by the tile page and the history list.
 */
public class MapActivity extends Activity {

    private WebView map;
    private TextView where;
    private double lat;
    private double lon;
    private String title = "Tile";
    private long time;
    private String uuid = "";
    private String addr = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        lat = in.getDoubleExtra("lat", 0);
        lon = in.getDoubleExtra("lon", 0);
        title = in.getStringExtra("title");
        if (TextUtils.isEmpty(title)) title = "Tile";
        time = in.getLongExtra("time", 0);
        uuid = in.getStringExtra("uuid");
        if (uuid == null) uuid = "";
        addr = in.getStringExtra("addr");
        if (addr == null) addr = "";

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF10141A);
        root.setPadding(dp(18), dp(18), dp(18), dp(18));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        Button back = new Button(this);
        back.setText("\u2039");
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        back.setOnClickListener(v -> finish());
        head.addView(back);

        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(title);
        name.setTextColor(Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        name.setTypeface(null, Typeface.BOLD);
        names.addView(name);

        TextView when = new TextView(this);
        when.setText(time > 0 ? formatWhen(time) : "Last seen");
        when.setTextColor(0xFF8FA0B5);
        when.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        names.addView(when);
        LinearLayout.LayoutParams namesLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        namesLp.setMarginStart(dp(10));
        head.addView(names, namesLp);
        root.addView(head);

        where = new TextView(this);
        where.setText(addr.isEmpty() ? "Looking up the place\u2026" : addr);
        where.setTextColor(0xFF7FD1AE);
        where.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams whereLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        whereLp.topMargin = dp(10);
        root.addView(where, whereLp);

        map = new WebView(this);
        map.setBackgroundColor(0xFF1A222C);
        WebSettings set = map.getSettings();
        set.setJavaScriptEnabled(true);
        set.setDomStorageEnabled(true);
        set.setBuiltInZoomControls(false);
        map.setVerticalScrollBarEnabled(false);
        map.setHorizontalScrollBarEnabled(false);
        map.setLongClickable(false);
        String html = "<!doctype html><html><head><meta name=\"viewport\" "
                + "content=\"width=device-width,initial-scale=1,maximum-scale=3,user-scalable=yes\">"
                + "<link rel=\"stylesheet\" href=\"https://unpkg.com/leaflet@1.9.4/dist/leaflet.css\">"
                + "<style>html,body,#m{height:100%;margin:0;background:#1A222C}"
                + ".leaflet-container{background:#1A222C}</style></head><body><div id=\"m\"></div>"
                + "<script src=\"https://unpkg.com/leaflet@1.9.4/dist/leaflet.js\"></script>"
                + "<script>var map=L.map('m',{zoomControl:true}).setView([" + lat + "," + lon + "],16);"
                + "L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,"
                + "attribution:'\\u00a9 OpenStreetMap'}).addTo(map);"
                + "L.circleMarker([" + lat + "," + lon + "],{radius:9,color:'#0E1A14',weight:3,"
                + "fillColor:'#7FD1AE',fillOpacity:1}).addTo(map);</script></body></html>";
        map.loadDataWithBaseURL("https://tile.openstreetmap.org", html, "text/html", "utf-8", null);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1A222C);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), 0x22FFFFFF);
        map.setBackground(bg);
        map.setClipToOutline(true);
        LinearLayout.LayoutParams mapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        mapLp.topMargin = dp(12);
        root.addView(map, mapLp);

        Button open = new Button(this);
        open.setText("Open in Maps");
        open.setOnClickListener(v -> openExternal());
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        openLp.topMargin = dp(10);
        root.addView(open, openLp);

        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars());
                v.setPadding(dp(18) + bars.left, dp(18) + bars.top,
                        dp(18) + bars.right, dp(18) + bars.bottom);
                return insets;
            });
        }
        setContentView(root);

        if (addr.isEmpty() && (lat != 0 || lon != 0)) {
            final double flat = lat, flon = lon;
            final String fUuid = uuid;
            final long fTime = time;
            new Thread(() -> {
                String found = Places.address(this, flat, flon);
                if (found.isEmpty()) return;
                runOnUiThread(() -> where.setText(found));
                if (!fUuid.isEmpty() && fTime > 0) History.setAddress(this, fUuid, fTime, found);
            }, "tile-geocode").start();
        }
    }

    private void openExternal() {
        String q = lat + "," + lon;
        String uri = "geo:" + q + "?q=" + q + "(" + Uri.encode(title) + ")";
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(uri)));
        } catch (Exception e) {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/maps?q=" + q)));
        }
    }

    private static String formatWhen(long t) {
        SimpleDateFormat f = new SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault());
        return "Seen " + f.format(new Date(t));
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
