package com.buddyapps.majictile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Watches the trackers you marked "alert if left behind". Every 45 seconds it listens for them
 * briefly; when one that was with you is no longer heard for five minutes, it alerts.
 */
public class GuardService extends Service {

    static final String ACTION_START = "com.buddyapps.majictile.GUARD_START";
    static final String ACTION_STOP = "com.buddyapps.majictile.GUARD_STOP";

    private static final String TAG = "MajicTile";
    private static final String CHANNEL_SERVICE = "guard";
    private static final String CHANNEL_ALERT = "left_behind";
    private static final int SERVICE_ID = 21;
    private static final int ALERT_ID = 22;

    private static final long SCAN_MS = 7000;
    private static final long INTERVAL_MS = 45000;
    private static final long LOST_MS = 5 * 60 * 1000L;
    /** An advertisement heard this recently counts as "here", even if this scan missed it. */
    private static final long HEARD_MS = 2 * 60 * 1000L;
    private static final long ARM_MS = 12 * 60 * 60 * 1000L;
    /** A tracker that is here all day needs a place in the history now and then, not every scan. */
    private static final long SIGHTING_MS = 3 * 60 * 1000L;
    /** A tracker this close is really with you; a faint advertisement from far away is not. */
    private static final int NEAR_RSSI = TileBle.NEAR_RSSI;
    /** Marks a tracker in a scan result that was proven here by a link or a connection. */
    private static final int HERE = -1000;

    static volatile boolean running;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private List<Tiles.Tile> watch = new ArrayList<>();
    private final Map<String, Long> lastSeen = new HashMap<>();
    private final Map<String, Long> lastLogged = new HashMap<>();
    private final Set<String> alerted = new HashSet<>();
    private PowerManager.WakeLock wake;
    private boolean busy;

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("magictile", MODE_PRIVATE);
        createChannels();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForegroundServiceNotification();
        } catch (Throwable e) {
            Log.w(TAG, "guard could not start: " + e.getMessage());
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        loadState();
        holdCpuAwake();
        handler.removeCallbacks(tick);
        handler.post(tick);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacks(tick);
        if (wake != null && wake.isHeld()) {
            try {
                wake.release();
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }

    /**
     * A tracked timer runs on the phone's awake clock: with the screen off and the phone asleep the
     * 45 second checks would only run when something else wakes it, so a left-behind alert could
     * come much too late. While the watch is on, keep the phone awake.
     */
    private void holdCpuAwake() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            if (wake == null) {
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajicTile:guard");
                wake.setReferenceCounted(false);
            }
            if (!wake.isHeld()) wake.acquire();
            Log.i(TAG, "guard: keeping the phone awake so the checks keep their 45 s rhythm");
        } catch (Throwable e) {
            Log.w(TAG, "guard could not hold the phone awake: " + e.getMessage());
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            List<Tiles.Tile> tiles = watchList();
            if (tiles.isEmpty()) {
                stopSelf();
                return;
            }
            watch = tiles;
            updateServiceNotification(tiles.size());
            if (!busy) {
                busy = true;
                final Map<String, Long> lastNow = new HashMap<>(lastSeen);
                final Set<String> alertedNow = new HashSet<>(alerted);
                new Thread(() -> {
                    Map<String, Integer> seen = new HashMap<>();
                    try {
                        seen = TileBle.scanOnce(GuardService.this, watch, SCAN_MS);
                        checkQuietTiles(seen, lastNow, alertedNow);
                    } catch (Throwable e) {
                        Log.w(TAG, "guard scan failed: " + e.getMessage());
                    }
                    final Map<String, Integer> result = seen;
                    handler.post(() -> {
                        busy = false;
                        evaluate(result);
                    });
                }, "tile-guard-scan").start();
            }
            handler.postDelayed(this, INTERVAL_MS);
        }
    };

    /**
     * Runs on the watch thread, after the scan. A tracker that answers no advertisement is not
     * necessarily gone: while the phone (or another app) holds a link it stays silent. Ask the
     * tracker itself before the alert logic treats it as missing.
     */
    private void checkQuietTiles(Map<String, Integer> seen, Map<String, Long> lastNow,
                                 Set<String> alertedNow) {
        long now = System.currentTimeMillis();
        for (Tiles.Tile t : watch) {
            if (isHere(seen, t)) {
                synchronized (seen) {
                    seen.put(t.uuid, HERE);
                }
                sight(t);
                continue;
            }
            if (alertedNow.contains(t.uuid)) continue; // already said so, don't keep scanning
            Long last = lastNow.get(t.uuid);
            if (last == null || last <= 0) continue;   // never seen nearby: nothing to lose
            long away = now - last;
            if (away > ARM_MS) continue;               // too long ago to call it left just now
            if (away <= LOST_MS) continue;             // quiet for a moment is not "left behind"
            Log.i(TAG, "presence: " + t.name + " quiet for " + (away / 60_000L) + " min");
            if (TileBle.verifyNearby(this, t, 12000,
                    "guard, quiet for " + (away / 60_000L) + " min")) {
                synchronized (seen) {
                    seen.put(t.uuid, HERE);
                }
                sight(t);
            }
        }
    }

    /**
     * Is the tracker with the phone? A weak advertisement from far away is not enough: the signal
     * must be reasonably strong, the phone must hold a working link, or the tracker must have
     * answered a connection just now.
     */
    private boolean isHere(Map<String, Integer> seen, Tiles.Tile t) {
        Integer rssi = seen.get(t.uuid);
        if (rssi != null) return rssi == HERE || rssi >= NEAR_RSSI;
        if (TileBle.linkedNow(t.uuid)) {
            int link = TileBle.linkedRssi(t.uuid);
            return link == Integer.MIN_VALUE || link >= NEAR_RSSI;
        }
        long ago = TileBle.heardAgo(t.uuid);
        return ago >= 0 && ago <= HEARD_MS && TileBle.heardRssi(t.uuid) >= NEAR_RSSI;
    }

    /** Note a sighting, with its place, but not more often than every few minutes. */
    private void sight(Tiles.Tile t) {
        long now = System.currentTimeMillis();
        Long was = lastLogged.get(t.uuid);
        if (was != null && now - was < SIGHTING_MS) return;
        lastLogged.put(t.uuid, now);
        Places.logSighting(this, t, false);
    }

    private void evaluate(Map<String, Integer> seen) {
        long now = System.currentTimeMillis();
        StringBuilder diag = new StringBuilder();
        for (Tiles.Tile t : watch) {
            Integer rssi = seen.get(t.uuid);
            boolean linked = TileBle.linkedNow(t.uuid);
            long heardAgo = TileBle.heardAgo(t.uuid);
            int heardRssi = TileBle.heardRssi(t.uuid);
            boolean heard = isHere(seen, t);

            if (diag.length() > 0) diag.append(" \u00b7 ");
            diag.append(t.name).append(": ");
            if (rssi != null && rssi != HERE) {
                diag.append("scan ").append(rssi).append(" dBm");
            } else if (rssi != null) {
                diag.append("here");
            } else if (linked) {
                int link = TileBle.linkedRssi(t.uuid);
                diag.append(link == Integer.MIN_VALUE ? "linked" : "link " + link + " dBm");
            } else if (heardAgo >= 0) {
                diag.append("sound ").append(heardRssi).append(" dBm ")
                        .append(heardAgo / 1000L).append(" s ago");
            } else {
                diag.append("not heard");
            }
            if (!heard && heardAgo >= 0) diag.append(" (too faint)");

            Long last = lastSeen.get(t.uuid);
            if (heard) {
                lastSeen.put(t.uuid, now);
                prefs.edit().putLong("seen_" + t.uuid, now).apply();
                alerted.remove(t.uuid);
                continue;
            }
            if (last == null) {
                last = prefs.getLong("seen_" + t.uuid, 0L);
                lastSeen.put(t.uuid, last);
            }
            if (last <= 0) continue;
            diag.append(", quiet ").append((now - last) / 60_000L).append(" min");
            // only alert for a tracker that was really with you recently
            if (now - last <= LOST_MS || now - last > ARM_MS) continue;
            if (alerted.contains(t.uuid)) continue;
            alerted.add(t.uuid);
            alert(t, last);
        }
        Log.i(TAG, "guard: " + diag);
    }

    private void alert(Tiles.Tile t, long last) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL_ALERT)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("You left " + t.name + " behind")
                .setContentText("Not nearby for 5 minutes \u00b7 last seen " + Tiles.ago(last))
                .setStyle(new Notification.BigTextStyle().bigText(
                        t.name + " has not been nearby for five minutes. Last seen " + Tiles.ago(last) + "."))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ALARM)
                .setPriority(Notification.PRIORITY_MAX)
                .build();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(ALERT_ID + t.uuid.hashCode() % 1000, n);
        Log.i(TAG, "left behind: " + t.name);
    }

    private List<Tiles.Tile> watchList() {
        Set<String> ids = new HashSet<>(prefs.getStringSet("watch", new HashSet<String>()));
        List<Tiles.Tile> list = new ArrayList<>();
        for (Tiles.Tile t : Tiles.load(this)) {
            if (ids.contains(t.uuid)) list.add(t);
        }
        return list;
    }

    private void loadState() {
        for (Tiles.Tile t : watchList()) {
            long v = prefs.getLong("seen_" + t.uuid, 0L);
            lastSeen.put(t.uuid, v);
        }
    }

    private void startForegroundServiceNotification() {
        updateServiceNotification(watchList().size());
    }

    private void updateServiceNotification(int count) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, GuardService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL_SERVICE)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("Watching " + count + (count == 1 ? " tracker" : " trackers"))
                .setContentText("Majic Tile alerts you if you leave one behind")
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(null, "Stop", stopPi).build())
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            if (Perms.has(this, android.Manifest.permission.ACCESS_FINE_LOCATION)) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            try {
                startForeground(SERVICE_ID, n, type);
            } catch (Throwable e) {
                // Android may refuse the location type when the service starts in the background;
                // the watch still works, only the places in the history would be missing
                Log.w(TAG, "guard: no location type (" + e.getMessage() + ")");
                startForeground(SERVICE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            }
        } else {
            startForeground(SERVICE_ID, n);
        }
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;

        NotificationChannel service = new NotificationChannel(CHANNEL_SERVICE,
                "Left-behind watch", NotificationManager.IMPORTANCE_LOW);
        service.setShowBadge(false);
        nm.createNotificationChannel(service);

        NotificationChannel alert = new NotificationChannel(CHANNEL_ALERT,
                "Left-behind alert", NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("Plays a loud alert when a watched tracker is left behind.");
        alert.enableVibration(true);
        alert.setVibrationPattern(new long[]{0, 500, 300, 500, 300, 800});
        alert.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
        alert.setBypassDnd(false);
        nm.createNotificationChannel(alert);
    }

    // ---------------------------------------------------------------- helpers for the app

    static void update(Context ctx) {
        Set<String> ids = new HashSet<>(ctx.getSharedPreferences("magictile", MODE_PRIVATE)
                .getStringSet("watch", new HashSet<String>()));
        Intent i = new Intent(ctx, GuardService.class).setAction(ids.isEmpty() ? ACTION_STOP : ACTION_START);
        try {
            if (ids.isEmpty() || !Perms.canScan(ctx)) {
                ctx.stopService(new Intent(ctx, GuardService.class));
            } else if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable e) {
            Log.w(TAG, "guard start failed: " + e.getMessage());
        }
    }
}
