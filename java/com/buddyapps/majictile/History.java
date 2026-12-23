package com.buddyapps.majictile;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where each tracker has been seen, kept in this app only: one entry per sighting with the time
 * and (when location is allowed) the spot. Grows at most a few entries per day per tile.
 */
final class History {

    private static final String FILE = "history.json";
    private static final int MAX = 600;
    private static final long MIN_GAP_MS = 10 * 60 * 1000L;
    private static final double MIN_MOVE_DEG = 0.002; // about 200 m

    static final class Entry {
        String uuid = "";
        String name = "";
        long t;
        double lat;
        double lon;
        String addr = "";
        String source = "";

        boolean hasSpot() {
            return lat != 0 || lon != 0;
        }

        String where() {
            if (addr != null && !addr.isEmpty()) return addr;
            if (hasSpot()) return String.format(java.util.Locale.US, "%.5f, %.5f", lat, lon);
            return "no place recorded";
        }
    }

    private History() {
    }

    static synchronized List<Entry> load(Context ctx) {
        List<Entry> out = new ArrayList<>();
        File f = new File(ctx.getFilesDir(), FILE);
        if (!f.exists()) return out;
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) break;
                read += n;
            }
            in.close();
            JSONArray arr = new JSONArray(new String(buf, 0, read, StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Entry e = new Entry();
                e.uuid = o.optString("u", "");
                e.name = o.optString("n", "");
                e.t = o.optLong("t", 0);
                e.lat = o.optDouble("lat", 0);
                e.lon = o.optDouble("lon", 0);
                e.addr = o.optString("a", "");
                e.source = o.optString("s", "");
                if (e.t > 0) out.add(e);
            }
        } catch (Exception e) {
            Log.w("MajicTile", "history read failed: " + e.getClass().getSimpleName());
        }
        return out;
    }

    private static synchronized void save(Context ctx, List<Entry> list) {
        JSONArray arr = new JSONArray();
        for (Entry e : list) {
            JSONObject o = new JSONObject();
            try {
                o.put("u", e.uuid);
                o.put("n", e.name);
                o.put("t", e.t);
                o.put("lat", e.lat);
                o.put("lon", e.lon);
                o.put("a", e.addr == null ? "" : e.addr);
                o.put("s", e.source == null ? "" : e.source);
            } catch (Exception ignored) {
            }
            arr.put(o);
        }
        try {
            FileOutputStream out = new FileOutputStream(new File(ctx.getFilesDir(), FILE));
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception e) {
            Log.w("MajicTile", "history save failed: " + e);
        }
    }

    /** Newest first for one tracker, or for every tracker when [uuid] is empty. */
    static List<Entry> recent(Context ctx, String uuid, int limit) {
        List<Entry> all = load(ctx);
        List<Entry> out = new ArrayList<>();
        for (Entry e : all) {
            if (uuid == null || uuid.isEmpty() || uuid.equals(e.uuid)) out.add(e);
        }
        Collections.sort(out, (a, b) -> Long.compare(b.t, a.t));
        if (out.size() > limit) out = new ArrayList<>(out.subList(0, limit));
        return out;
    }

    /** The most recent entry for a tracker, or null. */
    static Entry latest(Context ctx, String uuid) {
        List<Entry> list = recent(ctx, uuid, 1);
        return list.isEmpty() ? null : list.get(0);
    }

    /** The newest entry of every tracker, by UUID, in one read of the log. */
    static Map<String, Entry> latestByUuid(Context ctx) {
        Map<String, Entry> out = new HashMap<>();
        for (Entry e : load(ctx)) {
            Entry was = out.get(e.uuid);
            if (was == null || e.t > was.t) out.put(e.uuid, e);
        }
        return out;
    }

    /**
     * Record a sighting, unless the last one for this tracker is very recent or in the same spot.
     * Returns true when it was saved.
     */
    static synchronized boolean sighting(Context ctx, String uuid, String name, double lat, double lon,
                                         String addr, String source, boolean force) {
        List<Entry> all = load(ctx);
        Entry last = null;
        for (Entry e : all) {
            if (!uuid.equals(e.uuid)) continue;
            if (last == null || e.t > last.t) last = e;
        }
        long now = System.currentTimeMillis();
        if (!force && last != null) {
            boolean betterSpot = lat != 0 && lon != 0 && !last.hasSpot();
            boolean moved = lat != 0 && lon != 0 && last.hasSpot()
                    && (Math.abs(lat - last.lat) >= MIN_MOVE_DEG
                    || Math.abs(lon - last.lon) >= MIN_MOVE_DEG);
            // a real move is recorded at once; staying put is only noted every MIN_GAP_MS
            if (!betterSpot && !moved && now - last.t < MIN_GAP_MS) return false;
        }
        Entry e = new Entry();
        e.uuid = uuid;
        e.name = name;
        e.t = now;
        e.lat = lat;
        e.lon = lon;
        e.addr = addr == null ? "" : addr;
        e.source = source == null ? "" : source;
        all.add(e);
        trim(all);
        save(ctx, all);
        return true;
    }

    static synchronized void addSeeded(Context ctx, String uuid, String name, long t,
                                       double lat, double lon, String source) {
        boolean exists = false;
        for (Entry e : load(ctx)) {
            if (e.uuid.equals(uuid) && Math.abs(e.t - t) < 60_000L) {
                exists = true;
                break;
            }
        }
        if (exists) return;
        List<Entry> all = load(ctx);
        Entry e = new Entry();
        e.uuid = uuid;
        e.name = name;
        e.t = t;
        e.lat = lat;
        e.lon = lon;
        e.source = source == null ? "" : source;
        all.add(e);
        trim(all);
        save(ctx, all);
    }

    /** Fill in an address later, when the geocoder has answered. */
    static synchronized void setAddress(Context ctx, String uuid, long t, String addr) {
        if (addr == null || addr.isEmpty()) return;
        List<Entry> all = load(ctx);
        boolean changed = false;
        for (Entry e : all) {
            if (e.uuid.equals(uuid) && e.t == t && (e.addr == null || e.addr.isEmpty())) {
                e.addr = addr;
                changed = true;
            }
        }
        if (changed) save(ctx, all);
    }

    static synchronized void clear(Context ctx, String uuid) {
        if (uuid == null || uuid.isEmpty()) {
            save(ctx, new ArrayList<Entry>());
            return;
        }
        List<Entry> keep = new ArrayList<>();
        for (Entry e : load(ctx)) {
            if (!uuid.equals(e.uuid)) keep.add(e);
        }
        save(ctx, keep);
    }

    private static void trim(List<Entry> all) {
        if (all.size() <= MAX) return;
        Collections.sort(all, (a, b) -> Long.compare(a.t, b.t));
        while (all.size() > MAX) all.remove(0);
    }
}
