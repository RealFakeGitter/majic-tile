package com.buddyapps.majictile;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Looper;
import android.util.Log;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Last known position, street addresses, and the small map picture on a tile's page. */
final class Places {

    private static final String TAG = "MajicTile";

    private static final android.util.LruCache<String, Bitmap> TILES =
            new android.util.LruCache<String, Bitmap>(48);

    private Places() {
    }

    /** The phone's last known spot, or null when location is not allowed or not known yet. */
    @SuppressLint("MissingPermission")
    static Location lastKnown(Context ctx) {
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            long now = System.currentTimeMillis();
            for (String p : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
                try {
                    Location l = lm.getLastKnownLocation(p);
                    if (l == null) continue;
                    if (now - l.getTime() > 30 * 60 * 1000L) continue; // too stale to be useful
                    if (best == null || l.getTime() > best.getTime()) best = l;
                } catch (SecurityException e) {
                    return null;
                } catch (Exception ignored) {
                }
            }
            return best;
        } catch (Throwable e) {
            return null;
        }
    }

    /** How long a fix we asked the phone for is reused before asking again. */
    private static final long FIX_TTL_MS = 60_000L;
    /** How long to wait before a failed attempt is retried, so a scan loop does not wait each time. */
    private static final long FIX_RETRY_MS = 20_000L;
    private static final Object FIX_LOCK = new Object();
    private static Location cachedFix;
    private static long cachedFixAt;
    private static long lastAttemptAt;

    /**
     * The phone's position now: a fresh fix when one arrives, else the last known spot. Blocks up
     * to [waitMs], so only call it from a worker thread (on the main thread it uses the last spot).
     */
    static Location fix(Context ctx, long waitMs) {
        long now = System.currentTimeMillis();
        synchronized (FIX_LOCK) {
            if (cachedFix != null && now - cachedFixAt < FIX_TTL_MS) return cachedFix;
            if (now - lastAttemptAt < FIX_RETRY_MS) return lastKnown(ctx);
            lastAttemptAt = now;
        }
        Location fresh = requestFresh(ctx, waitMs);
        if (fresh != null) {
            synchronized (FIX_LOCK) {
                cachedFix = fresh;
                cachedFixAt = System.currentTimeMillis();
            }
            return fresh;
        }
        synchronized (FIX_LOCK) {
            // a spot from a few minutes ago still says where the phone is; better than no place
            if (cachedFix != null && now - cachedFixAt < 30 * 60 * 1000L) {
                Log.i(TAG, "place: no fresh fix, reusing the spot from "
                        + ((now - cachedFixAt) / 1000L) + " s ago");
                return cachedFix;
            }
        }
        Location last = lastKnown(ctx);
        Log.i(TAG, "place: no fresh fix and " + (last == null
                ? "no last known spot" : "a last known spot from "
                + (System.currentTimeMillis() - last.getTime()) / 1000L + " s ago"));
        return last;
    }

    /** Ask the phone for one location update and wait until one arrives or [waitMs] is up. */
    @SuppressLint("MissingPermission")
    private static Location requestFresh(Context ctx, long waitMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) return null; // would freeze the screen
        LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return null;
        List<String> providers = new ArrayList<>();
        try {
            for (String p : lm.getProviders(true)) {
                if (!LocationManager.PASSIVE_PROVIDER.equals(p)) providers.add(p);
            }
        } catch (Throwable e) {
            return null;
        }
        if (providers.isEmpty()) return null;

        final CountDownLatch got = new CountDownLatch(1);
        final Location[] best = {null};
        LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location l) {
                if (l == null) return;
                synchronized (best) {
                    if (best[0] == null || l.getAccuracy() <= best[0].getAccuracy()) best[0] = l;
                }
                got.countDown();
            }

            @Override
            public void onStatusChanged(String provider, int status, android.os.Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
            }
        };
        try {
            for (String p : providers) {
                try {
                    lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper());
                } catch (Throwable ignored) {
                }
            }
            got.await(Math.max(500L, waitMs), TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            return null;
        } finally {
            try {
                lm.removeUpdates(listener);
            } catch (Throwable ignored) {
            }
        }
        synchronized (best) {
            return best[0];
        }
    }

    /** "12 Main St, Town" for a spot, or "" when the geocoder has nothing (often offline). */
    @SuppressWarnings("deprecation")
    static String address(Context ctx, double lat, double lon) {
        try {
            if (!Geocoder.isPresent()) return "";
            Geocoder g = new Geocoder(ctx, Locale.getDefault());
            List<Address> list = g.getFromLocation(lat, lon, 1);
            if (list == null || list.isEmpty()) return "";
            Address a = list.get(0);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i <= a.getMaxAddressLineIndex(); i++) {
                String line = a.getAddressLine(i);
                if (line == null || line.trim().isEmpty()) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(line.trim());
            }
            if (sb.length() == 0) {
                String thorough = a.getThoroughfare();
                String locality = a.getLocality();
                if (thorough != null) sb.append(thorough);
                if (locality != null) {
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(locality);
                }
            }
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    /** Record that [tile] was heard nearby, with the phone's position now. */
    static void logSighting(Context ctx, Tiles.Tile tile, boolean force) {
        long now = System.currentTimeMillis();
        Location l = fix(ctx, 6000L);

        // The app heard this tile, so "last seen" moves even when the history passes on a repeat.
        SharedPreferences.Editor edit = ctx.getSharedPreferences("magictile", Context.MODE_PRIVATE)
                .edit().putLong("seen_" + tile.uuid, now);
        if (l != null) {
            edit.putLong("spot_lat_" + tile.uuid, Double.doubleToRawLongBits(l.getLatitude()));
            edit.putLong("spot_lon_" + tile.uuid, Double.doubleToRawLongBits(l.getLongitude()));
        }
        edit.apply();

        double lat = l == null ? 0 : l.getLatitude();
        double lon = l == null ? 0 : l.getLongitude();
        boolean saved = History.sighting(ctx, tile.uuid, tile.name, lat, lon, "",
                "seen nearby", force);
        if (!saved || l == null) return;
        History.Entry latest = History.latest(ctx, tile.uuid);
        if (latest == null) return;
        String addr = address(ctx, lat, lon);
        if (!addr.isEmpty()) History.setAddress(ctx, tile.uuid, latest.t, addr);
    }

    static Intent mapIntent(Context ctx, String uuid, String title, long t, double lat, double lon,
                            String addr) {
        Intent i = new Intent(ctx, MapActivity.class);
        i.putExtra("uuid", uuid == null ? "" : uuid);
        i.putExtra("title", title == null ? "" : title);
        i.putExtra("time", t);
        i.putExtra("lat", lat);
        i.putExtra("lon", lon);
        i.putExtra("addr", addr == null ? "" : addr);
        return i;
    }

    /**
     * A map picture around a spot, [w] by [h] pixels, drawn from OpenStreetMap tiles with a dot on
     * the spot. Returns null when not one tile could be loaded (offline). Call it off the UI thread.
     */
    static Bitmap mapBitmap(Context ctx, double lat, double lon, int w, int h, int zoom) {
        if (w <= 0 || h <= 0) return null;
        int n = 1 << zoom;
        double worldX = (lon + 180.0) / 360.0 * n * 256.0;
        double latRad = Math.toRadians(Math.max(-85.0, Math.min(85.0, lat)));
        double worldY = (1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI)
                / 2.0 * n * 256.0;
        double left = worldX - w / 2.0;
        double top = worldY - h / 2.0;

        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawColor(0xFF1A222C);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        int loaded = 0;

        int tx0 = (int) Math.floor(left / 256.0);
        int tx1 = (int) Math.floor((left + w) / 256.0);
        int ty0 = (int) Math.floor(top / 256.0);
        int ty1 = (int) Math.floor((top + h) / 256.0);
        for (int ty = ty0; ty <= ty1; ty++) {
            if (ty < 0 || ty >= n) continue;
            for (int tx = tx0; tx <= tx1; tx++) {
                Bitmap b = tile(ctx, zoom, ((tx % n) + n) % n, ty);
                if (b == null) continue;
                loaded++;
                canvas.drawBitmap(b, (float) (tx * 256 - left), (float) (ty * 256 - top), paint);
            }
        }
        if (loaded == 0) return null;

        Paint pin = new Paint(Paint.ANTI_ALIAS_FLAG);
        pin.setColor(0xFF7FD1AE);
        pin.setStyle(Paint.Style.FILL);
        canvas.drawCircle(w / 2f, h / 2f, dp(ctx, 8), pin);
        pin.setStyle(Paint.Style.STROKE);
        pin.setStrokeWidth(dp(ctx, 3));
        pin.setColor(0xFF0E1A14);
        canvas.drawCircle(w / 2f, h / 2f, dp(ctx, 8), pin);
        return out;
    }

    private static Bitmap tile(Context ctx, int z, int x, int y) {
        String key = z + "/" + x + "/" + y;
        Bitmap cached = TILES.get(key);
        if (cached != null) return cached;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("https://tile.openstreetmap.org/" + key + ".png")
                    .openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setRequestProperty("User-Agent", "MajicTile/0.9 (Android; open-source Tile companion)");
            InputStream in = c.getInputStream();
            Bitmap b = BitmapFactory.decodeStream(in);
            in.close();
            if (b != null) TILES.put(key, b);
            return b;
        } catch (Throwable e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
