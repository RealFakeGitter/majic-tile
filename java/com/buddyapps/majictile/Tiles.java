package com.buddyapps.majictile;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The tracker list and each tracker's BLE key: the built-in ones from assets/tiles.json plus any
 * the user adds later, which are kept in the app's prefs.
 */
final class Tiles {

    private static final String PREFS = "magictile";
    private static final String KEY_ADDED = "added_tiles";

    // Android's JSONException quotes the whole text it could not read, so the catch blocks below log
    // only its type: the text holds the trackers' secret keys.

    static final class Tile {
        String uuid = "";
        String name = "";
        String product = "";
        String archetype = "";
        String authKey = "";
        String tdt = "";
        double lat;
        double lon;
        long lastSeen;

        boolean hasLocation() {
            return lat != 0 || lon != 0;
        }

        String meta() {
            StringBuilder sb = new StringBuilder();
            if (!product.isEmpty()) sb.append(product);
            if (lastSeen > 0) {
                if (sb.length() > 0) sb.append(" \u00b7 ");
                sb.append("last seen ").append(ago(lastSeen));
            }
            return sb.toString();
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("uuid", uuid);
                o.put("name", name);
                o.put("product", product);
                o.put("archetype", archetype);
                o.put("authKey", authKey);
                o.put("tdt", tdt);
                o.put("lat", lat);
                o.put("lon", lon);
                o.put("lastSeen", lastSeen);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private Tiles() {
    }

    static List<Tile> load(Context ctx) {
        List<Tile> out = new ArrayList<>();
        readAsset(ctx, out);
        for (Tile t : added(ctx)) {
            boolean dupe = false;
            for (Tile have : out) {
                if (have.uuid.equals(t.uuid)) {
                    dupe = true;
                    break;
                }
            }
            if (!dupe) out.add(t);
        }
        applyLocalSightings(ctx, out);
        return out;
    }

    /**
     * The phone itself is the best source of "last seen": wherever this app last heard a tracker
     * (while ringing, finding or watching) beats the old spot imported from the Tile cloud.
     */
    private static void applyLocalSightings(Context ctx, List<Tile> out) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        for (Tile t : out) {
            long heard = p.getLong("seen_" + t.uuid, 0L);
            if (heard > t.lastSeen) t.lastSeen = heard;
            long latBits = p.getLong("spot_lat_" + t.uuid, Long.MIN_VALUE);
            long lonBits = p.getLong("spot_lon_" + t.uuid, Long.MIN_VALUE);
            if (latBits != Long.MIN_VALUE && lonBits != Long.MIN_VALUE) {
                double lat = Double.longBitsToDouble(latBits);
                double lon = Double.longBitsToDouble(lonBits);
                if (lat != 0 || lon != 0) {
                    t.lat = lat;
                    t.lon = lon;
                }
            }
        }
    }

    private static void readAsset(Context ctx, List<Tile> out) {
        try {
            InputStream in = ctx.getAssets().open("tiles.json");
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            JSONObject root = new JSONObject(sb.toString());
            JSONArray arr = root.optJSONArray("tiles");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                Tile t = fromJson(arr.optJSONObject(i));
                if (t != null) out.add(t);
            }
        } catch (Exception e) {
            Log.e("MajicTile", "Could not read tiles.json: " + e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------- added tiles

    static List<Tile> added(Context ctx) {
        List<Tile> out = new ArrayList<>();
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = p.getString(KEY_ADDED, "");
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                Tile t = fromJson(arr.optJSONObject(i));
                if (t != null) out.add(t);
            }
        } catch (Exception e) {
            Log.e("MajicTile", "Could not read added tiles: " + e.getClass().getSimpleName());
        }
        return out;
    }

    private static void saveAdded(Context ctx, List<Tile> tiles) {
        JSONArray arr = new JSONArray();
        for (Tile t : tiles) arr.put(t.toJson());
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_ADDED, arr.toString()).apply();
    }

    /** Add a tracker, or replace the one with the same UUID. Returns false for a bad key. */
    static boolean add(Context ctx, Tile tile) {
        if (tile == null || tile.uuid.isEmpty() || tile.authKey.isEmpty()) return false;
        List<Tile> list = added(ctx);
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).uuid.equals(tile.uuid)) {
                list.set(i, tile);
                replaced = true;
                break;
            }
        }
        if (!replaced) list.add(tile);
        saveAdded(ctx, list);
        return true;
    }

    static void removeAdded(Context ctx, String uuid) {
        List<Tile> list = added(ctx);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).uuid.equals(uuid)) list.remove(i);
        }
        saveAdded(ctx, list);
    }

    /**
     * Import trackers from pasted JSON: one tile object, an array of them, or {"tiles": [...]}.
     * Field names are accepted in the app's and the Tile cloud's spelling.
     * Returns how many were added, or -1 when nothing in the text looked like a tile.
     */
    static int importJson(Context ctx, String text) {
        if (text == null) return -1;
        String raw = text.trim();
        if (raw.isEmpty()) return -1;
        int start = raw.indexOf('{');
        int arrStart = raw.indexOf('[');
        if (start < 0 && arrStart < 0) return -1;
        int from = start < 0 ? arrStart : (arrStart < 0 ? start : Math.min(start, arrStart));
        try {
            String body = raw.substring(from);
            List<Tile> found = new ArrayList<>();
            if (body.startsWith("[")) {
                collect(new JSONArray(body), found);
            } else {
                JSONObject o = new JSONObject(body);
                JSONArray inner = o.optJSONArray("tiles");
                if (inner != null) {
                    collect(inner, found);
                } else {
                    Tile t = fromJson(o);
                    if (t != null) found.add(t);
                }
            }
            for (Tile t : found) add(ctx, t);
            return found.size();
        } catch (Exception e) {
            Log.w("MajicTile", "import failed: " + e.getClass().getSimpleName());
            return -1;
        }
    }

    /** Candidates from pasted or imported JSON, without saving them. */
    static List<Tile> parseJson(String text) {
        List<Tile> found = new ArrayList<>();
        if (text == null) return found;
        String raw = text.trim();
        if (raw.isEmpty()) return found;
        int obj = raw.indexOf('{');
        int arr = raw.indexOf('[');
        if (obj < 0 && arr < 0) return found;
        int from = obj < 0 ? arr : (arr < 0 ? obj : Math.min(obj, arr));
        try {
            String body = raw.substring(from);
            if (body.startsWith("[")) {
                collect(new JSONArray(body), found);
            } else {
                JSONObject o = new JSONObject(body);
                JSONArray inner = o.optJSONArray("tiles");
                if (inner != null) {
                    collect(inner, found);
                } else {
                    Tile t = fromJson(o);
                    if (t != null) found.add(t);
                }
            }
        } catch (Exception e) {
            Log.w("MajicTile", "parse failed: " + e.getClass().getSimpleName());
        }
        return found;
    }

    /** Every tracker the app already knows, built in or added later. */
    static java.util.Set<String> knownUuids(Context ctx) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (Tile t : load(ctx)) out.add(t.uuid);
        return out;
    }

    private static void collect(JSONArray arr, List<Tile> out) {
        for (int i = 0; i < arr.length(); i++) {
            Tile t = fromJson(arr.optJSONObject(i));
            if (t != null) out.add(t);
        }
    }

    /** Accepts the cloud's field spelling too (tile_uuid, auth_key, expected_tdt_cmd_config). */
    static Tile fromJson(JSONObject o) {
        if (o == null) return null;
        Tile t = new Tile();
        t.uuid = first(o, "uuid", "tile_uuid", "tileId", "id");
        t.name = first(o, "name", "tile_name");
        t.product = first(o, "product", "product_name");
        t.archetype = first(o, "archetype");
        t.authKey = first(o, "authKey", "auth_key");
        t.tdt = first(o, "tdt", "expected_tdt_cmd_config");
        t.lat = o.optDouble("lat", 0);
        t.lon = o.optDouble("lon", 0);
        t.lastSeen = o.optLong("lastSeen", 0);
        String u = t.uuid.toLowerCase().replace(":", "").replace("-", "").trim();
        t.uuid = u;
        t.authKey = t.authKey.trim();
        t.tdt = t.tdt.trim();
        t.name = t.name.trim().isEmpty() ? "Tile" : t.name.trim();
        if (u.isEmpty() || t.authKey.isEmpty()) return null;
        return t;
    }

    private static String first(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.optString(k, null);
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    /** For the "hidden tiles" list: a tile is user-added if it is not in the built-in set. */
    static boolean isAdded(Context ctx, String uuid) {
        for (Tile t : added(ctx)) {
            if (t.uuid.equals(uuid)) return true;
        }
        return false;
    }

    static String ago(long ts) {
        long s = (System.currentTimeMillis() - ts) / 1000;
        if (s < 0) s = 0;
        if (s < 60) return "just now";
        if (s < 3600) return (s / 60) + " min ago";
        if (s < 86400) return (s / 3600) + " h ago";
        long d = s / 86400;
        return d == 1 ? "yesterday" : d + " days ago";
    }
}
