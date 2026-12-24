package com.buddyapps.majictile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Majic Tile: an open-source companion for Tile trackers.
 *
 * The trackers' BLE keys live in assets/tiles.json. Ringing and the proximity check run locally
 * over Bluetooth, so they work without the Tile app, without the cloud, and offline.
 */
public class MainActivity extends Activity {

    private static final int MODE_IDLE = 0;
    private static final int MODE_RINGING = 1;
    private static final int MODE_FINDING = 2;

    private LinearLayout root;
    private TextView status;
    private Button foundButton;
    private Button stopButton;
    private TextView signalText;
    private ProgressBar meter;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private List<Tiles.Tile> tiles = new ArrayList<>();
    private Set<String> hidden = new HashSet<>();
    private Set<String> watch = new HashSet<>();

    private Tiles.Tile viewing;
    private int mode = MODE_IDLE;
    private volatile boolean stopFlag;
    private String message = "";
    private String lastSignalMsg;
    private long lastSightingAt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("magictile", MODE_PRIVATE);
        hidden = new HashSet<>(prefs.getStringSet("hidden", new HashSet<String>()));
        watch = new HashSet<>(prefs.getStringSet("watch", new HashSet<String>()));
        tiles = Tiles.load(this);
        seedHistory();

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF10141A);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(24));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        setContentView(scroll);

        if (Build.VERSION.SDK_INT >= 33) {
            OnBackInvokedCallback cb = this::goBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
        }

        render();
        askPermissions();
        GuardService.update(this);
        ButtonWatchService.update(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // pick up tiles added or removed on another screen before drawing the list
        reloadTiles();
        if (viewing == null) render();
        ButtonWatchService.update(this);
        // while the app is here the watch may add the location type, so history keeps its places
        GuardService.update(this);
        prefetchLinks();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Leaving the screen gives the trackers back their advertisements, so a Tile button can
        // ring this phone again; the next visit opens the links in advance instead.
        if (!isChangingConfigurations() && mode == MODE_IDLE) {
            TileBle.disconnectAll();
        }
    }

    /** Open the links in the background while the app is in front, so Find starts at once. */
    private void prefetchLinks() {
        final List<Tiles.Tile> copy = new ArrayList<>(tiles);
        new Thread(() -> {
            for (Tiles.Tile t : copy) {
                if (isFinishing() || isDestroyed() || mode != MODE_IDLE) return;
                TileBle.prefetch(MainActivity.this, t);
            }
        }, "tile-prefetch").start();
    }

    /** Reload the tiles and keep the open tile page pointing at the fresh copy of it. */
    private void reloadTiles() {
        String keep = viewing == null ? null : viewing.uuid;
        tiles = Tiles.load(this);
        viewing = null;
        if (keep != null) {
            for (Tiles.Tile t : tiles) {
                if (keep.equals(t.uuid)) {
                    viewing = t;
                    break;
                }
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopFlag = true;
        // don't stop a ring that came from a Tile button: its notification and screen handle that
        io.shutdownNow();
    }

    /** Hardware/gesture back: leave the tile page, or close the app from the list. */
    private void goBack() {
        if (viewing != null) {
            stopFlag = true;
            mode = MODE_IDLE;
            viewing = null;
            render();
            return;
        }
        finish();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        goBack();
    }

    // ---------------------------------------------------------------- screens

    private void render() {
        root.removeAllViews();
        status = null;
        foundButton = null;
        stopButton = null;
        signalText = null;
        meter = null;
        if (viewing == null) {
            renderHome();
        } else {
            renderTile(viewing);
        }
    }

    private void renderHome() {
        TextView title = new TextView(this);
        title.setText("Majic Tile");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(null, Typeface.BOLD);
        title.setOnLongClickListener(v -> {
            startSniff();
            return true;
        });
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Your Tile trackers, without the Tile app");
        sub.setTextColor(0xFF8FA0B5);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        root.addView(sub, marginTop(4));

        List<Tiles.Tile> visible = new ArrayList<>();
        for (Tiles.Tile t : tiles) if (!hidden.contains(t.uuid)) visible.add(t);

        if (visible.isEmpty()) {
            TextView none = new TextView(this);
            none.setText(tiles.isEmpty()
                    ? "No trackers found in the app's key file."
                    : "All trackers are hidden. Tap \"Hidden tiles\" below to bring them back.");
            none.setTextColor(0xFFFF8A80);
            root.addView(none, marginTop(24));
        } else {
            addLabel("Your trackers");
            addGrid(visible);
        }

        if (!hidden.isEmpty()) {
            Button hiddenButton = new Button(this);
            hiddenButton.setText("Hidden tiles (" + hidden.size() + ")");
            hiddenButton.setOnClickListener(v -> showHiddenDialog());
            root.addView(hiddenButton, marginTop(16));
        }

        Button sound = new Button(this);
        sound.setText("Phone ring sound: " + ringSoundName());
        sound.setOnClickListener(v -> pickRingSound());
        root.addView(sound, marginTop(20));

        TextView note = new TextView(this);
        note.setText("Pressing a Tile's button rings this phone with this sound, at full volume.");
        note.setTextColor(0xFF8FA0B5);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        root.addView(note, marginTop(6));

        renderExtras();
    }

    /** Add a tile, the Tile-button ring, and what the left-behind watch covers. */
    private void renderExtras() {
        addLabel("More");

        Button add = new Button(this);
        add.setText("Add tiles");
        add.setOnClickListener(v -> startActivity(new Intent(this, AddTilesActivity.class)));
        root.addView(add, marginTop(10));

        Button history = new Button(this);
        history.setText("Location history");
        history.setOnClickListener(v -> startActivity(new Intent(this, HistoryActivity.class)));
        root.addView(history, marginTop(8));

        boolean buttonRing = ButtonWatchService.wanted(this);
        Button enable = new Button(this);
        enable.setText("Ring when I press a Tile: " + (buttonRing ? "on" : "off"));
        enable.setOnClickListener(v -> {
            ButtonWatchService.setWanted(this, !ButtonWatchService.wanted(this));
            render();
        });
        root.addView(enable, marginTop(10));

        TextView ringNote = new TextView(this);
        ringNote.setText(buttonRing
                ? "Majic Tile hears the button press over Bluetooth: any Tile's button rings "
                        + "this phone loudly, even with the Tile app archived."
                : "Turn this on so pressing a Tile's button rings this phone without the Tile app.");
        ringNote.setTextColor(buttonRing ? 0xFF7FD1AE : 0xFF8FA0B5);
        ringNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        root.addView(ringNote, marginTop(6));

        long keep = prefs.getLong("keep_ms", TileBle.KEEP_DEFAULT_MS);
        Button link = new Button(this);
        link.setText("Bluetooth link: " + keepName(keep));
        link.setOnClickListener(v -> showKeepDialog());
        root.addView(link, marginTop(10));

        TextView linkNote = new TextView(this);
        linkNote.setText((keep == 0 || buttonRing)
                ? "The link closes as soon as a ring or Find ends, so every Tile button press is heard."
                : "The link is opened in advance while this screen is on and stays open after a ring "
                        + "or Find, so the next one starts at once. It closes when you leave the app, "
                        + "so a Tile's button can ring this phone again.");
        linkNote.setTextColor(0xFF8FA0B5);
        linkNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        root.addView(linkNote, marginTop(6));

        List<String> watched = new ArrayList<>();
        for (Tiles.Tile t : tiles) if (watch.contains(t.uuid)) watched.add(t.name);
        TextView guard = new TextView(this);
        if (watched.isEmpty()) {
            guard.setText("Left-behind alert: off. Open a tile and tap \"Alert me if I leave it behind\".");
        } else {
            StringBuilder sb = new StringBuilder("Left-behind alert on for ");
            for (int i = 0; i < watched.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(watched.get(i));
            }
            sb.append(". You get a loud alert after five minutes away.");
            guard.setText(sb.toString());
        }
        guard.setTextColor(0xFF8FA0B5);
        guard.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        root.addView(guard, marginTop(14));

        renderFullScreenHelp();
    }

    private static String keepName(long ms) {
        if (ms < 0) return "endless (until you leave the app)";
        if (ms == 0) return "off (close after each use)";
        long min = Math.max(1, ms / 60_000L);
        return min + (min == 1 ? " minute" : " minutes");
    }

    private void showKeepDialog() {
        final long[] values = {0L, 3 * 60_000L, 10 * 60_000L, 30 * 60_000L, -1L};
        final String[] names = {"Off \u2014 close after each use", "3 minutes", "10 minutes",
                "30 minutes", "Endless \u2014 until you leave the app"};
        long current = prefs.getLong("keep_ms", TileBle.KEEP_DEFAULT_MS);
        int checked = 1;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == current) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("Keep the Bluetooth link open")
                .setSingleChoiceItems(names, checked, (d, which) -> {
                    prefs.edit().putLong("keep_ms", values[which]).apply();
                    d.dismiss();
                    render();
                })
                .setNegativeButton("Disconnect now", (d, w) -> {
                    TileBle.disconnectAll();
                    Toast.makeText(this, "Bluetooth links closed.", Toast.LENGTH_SHORT).show();
                })
                .setPositiveButton("Cancel", null)
                .show();
    }

    /**
     * From Android 14 on, an app may not put its ringing screen over the lock screen until the
     * user allows "full-screen notifications" for it. Offer that switch when it is still off.
     */
    private void renderFullScreenHelp() {
        if (Build.VERSION.SDK_INT < 34) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null || nm.canUseFullScreenIntent()) return;

        Button allow = new Button(this);
        allow.setText("Allow the \u201cFound it\u201d screen to pop up");
        allow.setOnClickListener(v -> {
            try {
                Intent i = new Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT");
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Throwable e) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Throwable ignored) {
                }
            }
        });
        root.addView(allow, marginTop(12));

        TextView note = new TextView(this);
        note.setText("Android is blocking the ringing screen from covering your lock screen. "
                + "The ring still shows as a notification.");
        note.setTextColor(0xFFFFB74D);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        root.addView(note, marginTop(6));
    }

    /**
     * Test helper: for a minute, write down every advertisement the trackers send, so we can see
     * what changes when a Tile's button is pressed.
     */
    private void startSniff() {
        Toast.makeText(this, "Listening for two minutes \u2014 press a Tile's button now.",
                Toast.LENGTH_LONG).show();
        Log.i("MajicTile", "SNIFF start");
        io.execute(() -> {
            try {
                int n = TileBle.sniff(this, new ArrayList<>(tiles), 120_000L,
                        text -> Log.i("MajicTile", text));
                Log.i("MajicTile", "SNIFF end " + n);
                ui.post(() -> Toast.makeText(this, "Done: " + n + " adverts written to the log.",
                        Toast.LENGTH_LONG).show());
            } catch (Throwable t) {
                Log.e("MajicTile", "SNIFF failed", t);
                ui.post(() -> Toast.makeText(this, "Listening failed: " + t.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        });
    }

    /** Two per row, square cards like the Tile app. */
    private void addGrid(List<Tiles.Tile> visible) {
        int gap = dp(12);
        int width = getResources().getDisplayMetrics().widthPixels - dp(20) * 2;
        int cell = (width - gap) / 2;

        LinearLayout row = null;
        for (int i = 0; i < visible.size(); i++) {
            if (i % 2 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = gap;
                root.addView(row, lp);
            }
            LinearLayout cellView = tileCell(visible.get(i), cell);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cell, cell);
            if (i % 2 == 0) lp.setMarginEnd(gap);
            row.addView(cellView, lp);
        }
    }

    private LinearLayout tileCell(Tiles.Tile t, int size) {
        int kind = Icons.kindOf(t.archetype, t.name);
        int color = Icons.colorOf(kind);

        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1A222C);
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), 0x22FFFFFF);
        cell.setBackground(bg);
        cell.setClickable(true);
        cell.setOnClickListener(v -> openTile(t));

        ImageView icon = new ImageView(this);
        icon.setImageBitmap(Icons.create(kind, dp(52), color));
        cell.addView(icon, new LinearLayout.LayoutParams(dp(52), dp(52)));

        TextView name = new TextView(this);
        name.setText(t.name);
        name.setTextColor(Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        name.setTypeface(null, Typeface.BOLD);
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        cell.addView(name, marginTop(8));

        Button find = new Button(this);
        find.setText("Find");
        find.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        find.setMinHeight(0);
        find.setMinimumHeight(0);
        find.setPadding(dp(12), 0, dp(12), 0);
        find.setOnClickListener(v -> quickRing(t));
        LinearLayout.LayoutParams findLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        findLp.topMargin = dp(6);
        cell.addView(find, findLp);

        if (t.lastSeen > 0 && System.currentTimeMillis() - t.lastSeen < 7L * 86400_000L) {
            TextView seen = new TextView(this);
            seen.setText(Tiles.ago(t.lastSeen));
            seen.setTextColor(0xFF8FA0B5);
            seen.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            seen.setGravity(Gravity.CENTER);
            cell.addView(seen, marginTop(2));
        }
        return cell;
    }

    private void renderTile(Tiles.Tile t) {
        Button back = new Button(this);
        back.setText("\u2039 All tiles");
        back.setOnClickListener(v -> {
            stopFlag = true;
            mode = MODE_IDLE;
            viewing = null;
            render();
        });
        root.addView(back);

        int kind = Icons.kindOf(t.archetype, t.name);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(this);
        icon.setImageBitmap(Icons.create(kind, dp(64), Icons.colorOf(kind)));
        head.addView(icon, new LinearLayout.LayoutParams(dp(64), dp(64)));

        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(t.name);
        name.setTextColor(Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        name.setTypeface(null, Typeface.BOLD);
        names.addView(name);
        TextView meta = new TextView(this);
        meta.setText(t.meta());
        meta.setTextColor(0xFF8FA0B5);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        names.addView(meta);
        head.addView(names, marginStart(14));
        root.addView(head, marginTop(16));

        status = new TextView(this);
        status.setTextColor(0xFF7FD1AE);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setText(message.isEmpty() ? "Ready" : message);
        root.addView(status, marginTop(18));

        meter = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        meter.setMax(100);
        meter.setProgress(0);
        meter.setVisibility(View.GONE);
        root.addView(meter, marginTop(10));

        signalText = new TextView(this);
        signalText.setTextColor(Color.WHITE);
        signalText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        signalText.setVisibility(View.GONE);
        root.addView(signalText, marginTop(6));

        if (mode == MODE_RINGING) {
            foundButton = new Button(this);
            foundButton.setText("Cancel");
            foundButton.setOnClickListener(v -> {
                stopFlag = true;
                foundButton.setEnabled(false);
                setStatus("Stopping\u2026", false);
            });
            root.addView(foundButton, marginTop(22));
        } else if (mode == MODE_FINDING) {
            signalText.setVisibility(View.VISIBLE);
            signalText.setText("Listening\u2026");
            meter.setVisibility(View.VISIBLE);
            stopButton = new Button(this);
            stopButton.setText("Stop");
            stopButton.setOnClickListener(v -> {
                stopFlag = true;
                stopButton.setEnabled(false);
                setStatus("Stopping\u2026", false);
            });
            root.addView(stopButton, marginTop(22));
        } else {
            Button ring = new Button(this);
            ring.setText("Ring");
            ring.setOnClickListener(v -> ring(t));
            root.addView(ring, marginTop(22));

            Button find = new Button(this);
            find.setText("Find");
            find.setOnClickListener(v -> find(t));
            root.addView(find, marginTop(8));

            History.Entry latest = History.latest(this, t.uuid);
            if (t.hasLocation() || (latest != null && latest.hasSpot())) {
                root.addView(mapPreview(t), marginTop(18));
            }

            Button history = new Button(this);
            history.setText("Location history");
            history.setOnClickListener(v -> startActivity(new Intent(this, HistoryActivity.class)
                    .putExtra("uuid", t.uuid).putExtra("name", t.name)));
            root.addView(history, marginTop(8));

            Button leave = new Button(this);
            leave.setText(watch.contains(t.uuid)
                    ? "Left-behind alert: on"
                    : "Alert me if I leave it behind");
            leave.setOnClickListener(v -> toggleWatch(t));
            root.addView(leave, marginTop(8));

            Button hide = new Button(this);
            hide.setText("Hide from list");
            hide.setOnClickListener(v -> hide(t));
            root.addView(hide, marginTop(8));

            if (Tiles.isAdded(this, t.uuid)) {
                Button forget = new Button(this);
                forget.setText("Remove this tile");
                forget.setOnClickListener(v -> {
                    new AlertDialog.Builder(this)
                            .setTitle("Remove " + t.name + "?")
                            .setMessage("Its key is deleted from this app. You can add it again later.")
                            .setPositiveButton("Remove", (d, w) -> {
                                Tiles.removeAdded(this, t.uuid);
                                watch.remove(t.uuid);
                                saveWatch();
                                hidden.remove(t.uuid);
                                saveHidden();
                                tiles = Tiles.load(this);
                                viewing = null;
                                mode = MODE_IDLE;
                                render();
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                });
                root.addView(forget, marginTop(8));
            }
        }

        TextView hint = new TextView(this);
        hint.setText("Ring keeps the tracker ringing until you tap Found it or press its button. "
                + "Find shows the signal strength as you walk around.");
        hint.setTextColor(0xFF5D6B7D);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        root.addView(hint, marginTop(22));
    }

    // ---------------------------------------------------------------- ring sound

    private String ringSoundName() {
        String raw = prefs.getString("ring_uri", null);
        if (raw == null || raw.isEmpty()) return "built-in beep";
        try {
            Ringtone r = RingtoneManager.getRingtone(this, Uri.parse(raw));
            if (r != null) {
                String title = r.getTitle(this);
                if (title != null && !title.isEmpty()) return title;
            }
        } catch (Exception ignored) {
        }
        return "chosen sound";
    }

    private void pickRingSound() {
        Intent i = new Intent(RingtoneManager.ACTION_RINGTONE_PICKER);
        i.putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM);
        i.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true);
        i.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false);
        i.putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Phone ring sound");
        String raw = prefs.getString("ring_uri", null);
        if (raw != null && !raw.isEmpty()) {
            i.putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri.parse(raw));
        }
        try {
            startActivityForResult(i, 11);
        } catch (Exception e) {
            Toast.makeText(this, "No ringtone picker on this phone.", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != 11 || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI);
        if (uri == null) {
            prefs.edit().remove("ring_uri").apply();
        } else {
            prefs.edit().putString("ring_uri", uri.toString()).apply();
        }
        render();
    }

    // ---------------------------------------------------------------- actions

    private void openTile(Tiles.Tile t) {
        viewing = t;
        mode = MODE_IDLE;
        stopFlag = false;
        message = "";
        render();
    }

    /** The card's Find button: ring the tracker right away, with Found it on its page. */
    private void quickRing(Tiles.Tile t) {
        viewing = t;
        stopFlag = false;
        ring(t);
    }

    private void ring(Tiles.Tile t) {
        mode = MODE_RINGING;
        stopFlag = false;
        message = "Looking for " + t.name + "\u2026";
        render();
        io.execute(() -> {
            try {
                boolean byButton = TileBle.ringLoop(MainActivity.this, t, 2, this::step, () -> stopFlag);
                // the tracker is right here: note where "here" is now, not where the cloud last saw it
                Places.logSighting(MainActivity.this, t, false);
                message = byButton ? "Stopped: you pressed the button on " + t.name + "." : "Stopped.";
            } catch (Throwable e) {
                message = describe(e);
            } finally {
                mode = MODE_IDLE;
                ui.post(() -> {
                    reloadTiles();
                    render();
                });
            }
        });
    }

    private void find(Tiles.Tile t) {
        mode = MODE_FINDING;
        stopFlag = false;
        lastSightingAt = 0;
        message = "Listening for " + t.name + "\u2026";
        render();
        io.execute(() -> {
            try {
                lastSignalMsg = null;
                TileBle.measure(MainActivity.this, t, 300000, this::step, () -> stopFlag, (rssi, close) -> {
                    lastSignalMsg = rssi + " dBm \u00b7 " + close;
                    long now = System.currentTimeMillis();
                    if (now - lastSightingAt > 4 * 60_000L) {
                        lastSightingAt = now;
                        Places.logSighting(MainActivity.this, t, false);
                    }
                    ui.post(() -> showSignal(rssi, close));
                });
                message = lastSignalMsg == null ? "Scan stopped." : "Strongest: " + lastSignalMsg;
            } catch (Throwable e) {
                message = describe(e);
            } finally {
                mode = MODE_IDLE;
                ui.post(() -> {
                    reloadTiles();
                    render();
                });
            }
        });
    }

    private void showSignal(int rssi, String closeness) {
        if (signalText != null) {
            signalText.setText(rssi + " dBm \u00b7 " + closeness);
        }
        if (meter != null) {
            int pct = Math.max(0, Math.min(100, (rssi + 100) * 100 / 60));
            meter.setProgress(pct);
        }
        if (status != null && mode == MODE_FINDING) {
            status.setText("Walk around \u2014 stronger is closer.");
        }
    }

    private void toggleWatch(Tiles.Tile t) {
        if (watch.contains(t.uuid)) {
            watch.remove(t.uuid);
            Toast.makeText(this, "No alert for " + t.name, Toast.LENGTH_SHORT).show();
        } else {
            watch.add(t.uuid);
            Toast.makeText(this, "You'll be alerted if " + t.name + " is left behind",
                    Toast.LENGTH_SHORT).show();
        }
        saveWatch();
        GuardService.update(this);
        render();
    }

    private void saveWatch() {
        prefs.edit().putStringSet("watch", new HashSet<>(watch)).apply();
    }

    /** Put the built-in tiles' cloud "last seen" spots into the log once, so history starts full. */
    private void seedHistory() {
        Map<String, History.Entry> have = History.latestByUuid(this);
        for (Tiles.Tile t : tiles) {
            if (t.lastSeen > 0 && t.hasLocation() && !have.containsKey(t.uuid)) {
                History.addSeeded(this, t.uuid, t.name, t.lastSeen, t.lat, t.lon, "Tile cloud");
            }
        }
    }

    private void openNotificationAccess() {
        try {
            startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
        } catch (Exception e) {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
            } catch (Exception ignored) {
                Toast.makeText(this, "Open Settings \u203a Apps \u203a Special access \u203a "
                        + "Notification access", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void hide(Tiles.Tile t) {
        hidden.add(t.uuid);
        saveHidden();
        viewing = null;
        mode = MODE_IDLE;
        render();
    }

    private void showHiddenDialog() {
        List<Tiles.Tile> list = new ArrayList<>();
        for (Tiles.Tile t : tiles) if (hidden.contains(t.uuid)) list.add(t);
        String[] names = new String[list.size()];
        for (int i = 0; i < list.size(); i++) names[i] = list.get(i).name;
        new AlertDialog.Builder(this)
                .setTitle("Hidden tiles")
                .setItems(names, (d, which) -> {
                    hidden.remove(list.get(which).uuid);
                    saveHidden();
                    render();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void saveHidden() {
        prefs.edit().putStringSet("hidden", new HashSet<>(hidden)).apply();
    }

    private void step(String text) {
        Log.i("MajicTile", text);
        ui.post(() -> {
            if (status != null) status.setText(text);
            if (foundButton != null && text.startsWith("Ringing")) {
                foundButton.setText("Found it");
                foundButton.setEnabled(true);
                foundButton.setBackgroundTintList(ColorStateList.valueOf(0xFF1F8A5F));
            }
        });
    }

    /** The last seen spot as a small picture; tapping it opens the full map screen. */
    private View mapPreview(Tiles.Tile t) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);

        FrameLayout frame = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1A222C);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), 0x22FFFFFF);
        frame.setBackground(bg);
        frame.setClipToOutline(true);

        final ImageView picture = new ImageView(this);
        picture.setScaleType(ImageView.ScaleType.FIT_XY);
        picture.setBackgroundColor(0xFF1A222C);
        frame.addView(picture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(170)));

        final TextView loading = new TextView(this);
        loading.setText("Loading map\u2026");
        loading.setTextColor(0xFF8FA0B5);
        loading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        FrameLayout.LayoutParams loadingLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        loadingLp.gravity = Gravity.CENTER;
        frame.addView(loading, loadingLp);

        final int width = getResources().getDisplayMetrics().widthPixels - dp(40);
        final int height = dp(170);
        io.execute(() -> {
            Bitmap shot = Places.mapBitmap(this, t.lat, t.lon, width, height, 15);
            ui.post(() -> {
                if (shot != null) {
                    picture.setImageBitmap(shot);
                    loading.setVisibility(View.GONE);
                } else {
                    loading.setText("Map needs internet");
                }
            });
        });

        picture.setOnClickListener(v -> openTileMap(t));
        wrap.addView(frame);

        TextView caption = new TextView(this);
        caption.setText("Last seen " + Tiles.ago(t.lastSeen) + " \u00b7 \u00a9 OpenStreetMap");
        caption.setTextColor(0xFF8FA0B5);
        caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        caption.setPadding(dp(12), dp(8), dp(12), 0);
        wrap.addView(caption);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button map = new Button(this);
        map.setText("Map");
        map.setOnClickListener(v -> openTileMap(t));
        Button outside = new Button(this);
        outside.setText("Open in Maps");
        outside.setOnClickListener(v -> openMap(t));
        row.addView(map, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(outside, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(6);
        wrap.addView(row, rowLp);

        return wrap;
    }

    /** The in-app map of where this tracker was last heard: zoom, drag, and Open in Maps. */
    private void openTileMap(Tiles.Tile t) {
        History.Entry e = History.latest(this, t.uuid);
        double lat = e != null && e.hasSpot() ? e.lat : t.lat;
        double lon = e != null && e.hasSpot() ? e.lon : t.lon;
        long when = e != null ? e.t : t.lastSeen;
        startActivity(Places.mapIntent(this, t.uuid, t.name, when, lat, lon,
                e == null ? "" : e.addr));
    }

    private void openMap(Tiles.Tile t) {
        String q = t.lat + "," + t.lon;
        String uri = "geo:" + q + "?q=" + q + "(" + Uri.encode(t.name) + ")";
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(uri)));
        } catch (Exception e) {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/maps?q=" + q)));
        }
    }

    private String describe(Throwable e) {
        String msg = e.getMessage();
        return TextUtils.isEmpty(msg) ? e.toString() : msg;
    }

    private void setStatus(String text, boolean error) {
        if (status == null) return;
        status.setText(text);
        status.setTextColor(error ? 0xFFFF8A80 : 0xFF7FD1AE);
    }

    // ---------------------------------------------------------------- permissions

    private void askPermissions() {
        List<String> want = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                want.add(Manifest.permission.BLUETOOTH_SCAN);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                want.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            want.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            want.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            want.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!want.isEmpty()) requestPermissions(want.toArray(new String[0]), 10);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] granted) {
        super.onRequestPermissionsResult(code, permissions, granted);
        boolean ok = true;
        for (int g : granted) if (g != PackageManager.PERMISSION_GRANTED) ok = false;
        // now that the user has answered, start the Bluetooth watches if they may scan
        ButtonWatchService.update(this);
        GuardService.update(this);
        if (!ok) {
            new AlertDialog.Builder(this)
                    .setTitle("Permission needed")
                    .setMessage("Majic Tile needs Nearby devices to find and ring your Tiles, and Location "
                            + "to save where they were last seen.")
                    .setPositiveButton("OK", null)
                    .show();
        }
    }

    // ---------------------------------------------------------------- layout helpers

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams marginTop(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(px);
        return lp;
    }

    private LinearLayout.LayoutParams marginStart(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(px));
        return lp;
    }

    private void addLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text.toUpperCase());
        tv.setTextColor(0xFF7FD1AE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setLetterSpacing(0.1f);
        root.addView(tv, marginTop(22));
    }
}
