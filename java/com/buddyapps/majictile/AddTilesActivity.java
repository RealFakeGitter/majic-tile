package com.buddyapps.majictile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Add trackers without typing keys: look at the Tile app's own account (or an export the user
 * copied), keep only tiles Majic Tile does not know yet, and let the user tick which ones to add.
 */
public class AddTilesActivity extends Activity {

    private static final int PICK_FILE = 21;

    private LinearLayout list;
    private TextView note;
    private final List<Tiles.Tile> candidates = new ArrayList<>();
    private final List<CheckBox> boxes = new ArrayList<>();
    private Button addButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF10141A);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(20), dp(20), dp(24));
        scroll.addView(root, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        setContentView(scroll);

        Button back = new Button(this);
        back.setText("\u2039 Back");
        back.setOnClickListener(v -> finish());
        root.addView(back);

        TextView title = new TextView(this);
        title.setText("Add tiles");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title, marginTop(10));

        TextView sub = new TextView(this);
        sub.setText("Majic Tile lists only the trackers that are not in your app yet. Tick the ones "
                + "you want. Their keys stay on this phone.");
        sub.setTextColor(0xFF8FA0B5);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        root.addView(sub, marginTop(4));

        Button scan = new Button(this);
        scan.setText("Scan the Tile app");
        scan.setOnClickListener(v -> scanTileApp());
        root.addView(scan, marginTop(16));

        Button clipboard = new Button(this);
        clipboard.setText("Use the clipboard");
        clipboard.setOnClickListener(v -> readClipboard());
        root.addView(clipboard, marginTop(8));

        Button file = new Button(this);
        file.setText("Choose a key file");
        file.setOnClickListener(v -> pickFile());
        root.addView(file, marginTop(8));

        Button manual = new Button(this);
        manual.setText("Paste a key by hand");
        manual.setOnClickListener(v -> manualDialog());
        root.addView(manual, marginTop(8));

        note = new TextView(this);
        note.setTextColor(0xFF8FA0B5);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        note.setText("Scanning the Tile app needs root for Majic Tile. Without it, copy the Tile app's "
                + "export and tap Use the clipboard.");
        root.addView(note, marginTop(12));

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);
    }

    // ------------------------------------------------------------ where tiles come from

    private void scanTileApp() {
        say("Reading the Tile app\u2026", false);
        new Thread(() -> {
            TileImport.Result result = TileImport.fromTileApp(AddTilesActivity.this);
            runOnUiThread(() -> {
                if (result.tiles == null) {
                    say(result.problem, true);
                    return;
                }
                say("The Tile app has " + result.tiles.size() + " tiles.", false);
                showCandidates(result.tiles);
            });
        }, "tile-import").start();
    }

    private void readClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                say("The clipboard is empty.", true);
                return;
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                say("The clipboard is empty.", true);
                return;
            }
            CharSequence text = clip.getItemAt(0).coerceToText(this);
            handle(Tiles.parseJson(text == null ? "" : text.toString()));
        } catch (Exception e) {
            say("Could not read the clipboard.", true);
        }
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, PICK_FILE);
        } catch (Exception e) {
            say("No file picker on this phone.", true);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_FILE || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) {
                say("Could not open that file.", true);
                return;
            }
            StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
            handle(Tiles.parseJson(sb.toString()));
        } catch (Exception e) {
            say("Could not read that file.", true);
        }
    }

    private void manualDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), 0);

        TextView help = new TextView(this);
        help.setText("Paste a tile's key block: the tile's id and its auth key, for example "
                + "{\"uuid\": \"1a2b3c4d5e6f7788\", \"name\": \"Keys\", \"authKey\": \"U87ZV6...\"}.");
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        help.setTextColor(0xFF8FA0B5);
        box.addView(help);

        EditText input = new EditText(this);
        input.setHint("{\"uuid\": \"...\", \"name\": \"...\", \"authKey\": \"...\"}");
        input.setMinLines(5);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        box.addView(input, lp);

        new AlertDialog.Builder(this)
                .setTitle("Paste a key")
                .setView(box)
                .setPositiveButton("Add", (d, w) -> {
                    int n = Tiles.importJson(this, input.getText().toString());
                    if (n <= 0) {
                        say("That did not contain a tile id and auth key.", true);
                        return;
                    }
                    Toast.makeText(this, n == 1 ? "Tile added" : n + " tiles added",
                            Toast.LENGTH_SHORT).show();
                    setResult(RESULT_OK);
                    finish();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ------------------------------------------------------------ the picker

    private void handle(List<Tiles.Tile> parsed) {
        if (parsed.isEmpty()) {
            say("That did not look like Tile keys: each tile needs an id and an auth key.", true);
            return;
        }
        showCandidates(parsed);
    }

    private void showCandidates(List<Tiles.Tile> parsed) {
        Set<String> known = Tiles.knownUuids(this);
        Set<String> seen = new HashSet<>();
        List<Tiles.Tile> fresh = new ArrayList<>();
        List<String> already = new ArrayList<>();
        int phones = 0;
        for (Tiles.Tile t : parsed) {
            if (!seen.add(t.uuid)) continue;
            if (known.contains(t.uuid)) {
                String name = t.name.replaceAll("\\s*\\(Replaced\\)$", "").trim();
                if (!already.contains(name)) already.add(name);
            } else if ("PHONE".equalsIgnoreCase(t.archetype)) {
                // a phone that has the Tile app, not a tracker: nothing to ring over BLE
                phones++;
            } else {
                fresh.add(t);
            }
        }

        list.removeAllViews();
        candidates.clear();
        boxes.clear();
        addButton = null;

        if (fresh.isEmpty()) {
            TextView none = new TextView(this);
            String text = already.isEmpty()
                    ? "No trackers with a key were found."
                    : "Every tracker in there is already in Majic Tile: " + join(already)
                    + ". Nothing to add.";
            if (phones > 0) text += " (" + phones + " phone" + (phones == 1 ? "" : "s")
                    + " in the Tile app " + (phones == 1 ? "is" : "are") + " skipped: a phone, "
                    + "not a tracker.)";
            none.setText(text);
            none.setTextColor(0xFF8FA0B5);
            none.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            list.addView(none, marginTop(16));
            return;
        }

        TextView head = new TextView(this);
        head.setText("NEW TRACKERS (" + fresh.size() + ")");
        head.setTextColor(0xFF7FD1AE);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        head.setLetterSpacing(0.08f);
        list.addView(head, marginTop(18));

        for (Tiles.Tile t : fresh) {
            candidates.add(t);
            CheckBox box = new CheckBox(this);
            String label = t.name;
            if (t.product != null && !t.product.isEmpty()) label += " \u00b7 " + t.product;
            box.setText(label);
            box.setTextColor(Color.WHITE);
            box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            box.setChecked(true);
            box.setOnCheckedChangeListener((b, c) -> updateAddButton());
            boxes.add(box);
            list.addView(box, marginTop(6));
        }

        if (phones > 0) {
            TextView phonesNote = new TextView(this);
            phonesNote.setText("Skipped " + phones + " phone" + (phones == 1 ? "" : "s")
                    + " that have the Tile app: those are phones, not trackers to ring.");
            phonesNote.setTextColor(0xFF8FA0B5);
            phonesNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            list.addView(phonesNote, marginTop(10));
        }

        if (!already.isEmpty()) {
            TextView skip = new TextView(this);
            skip.setText("Already in Majic Tile, skipped: " + join(already));
            skip.setTextColor(0xFF8FA0B5);
            skip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            list.addView(skip, marginTop(12));
        }

        addButton = new Button(this);
        addButton.setOnClickListener(v -> addSelected());
        list.addView(addButton, marginTop(16));
        updateAddButton();
    }

    private void updateAddButton() {
        if (addButton == null) return;
        int n = 0;
        for (CheckBox b : boxes) if (b.isChecked()) n++;
        addButton.setText(n == 1 ? "Add 1 tile" : "Add " + n + " tiles");
        addButton.setEnabled(n > 0);
    }

    private void addSelected() {
        int added = 0;
        for (int i = 0; i < candidates.size() && i < boxes.size(); i++) {
            if (boxes.get(i).isChecked() && Tiles.add(this, candidates.get(i))) added++;
        }
        if (added <= 0) {
            say("Nothing was selected.", true);
            return;
        }
        Toast.makeText(this, added == 1 ? "Tile added" : added + " tiles added",
                Toast.LENGTH_SHORT).show();
        setResult(RESULT_OK);
        finish();
    }

    // ------------------------------------------------------------ helpers

    private void say(String text, boolean problem) {
        note.setText(text);
        note.setTextColor(problem ? 0xFFFF8A80 : 0xFF8FA0B5);
    }

    private static String join(List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(names.get(i));
        }
        return sb.toString();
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
