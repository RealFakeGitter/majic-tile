package com.buddyapps.majictile;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Base64;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Rings this phone when a Tile's button is pressed, straight from the Bluetooth advertisement.
 *
 * It never talks to the cloud and does not need the Tile app: a tracker marks its advertisement
 * while its button is pressed (the flags byte of the 0xFEED service data goes from 0x00 to 0x01),
 * and this service watches for that. Once the phone rings, the tracker sounds briefly to confirm.
 */
public class ButtonWatchService extends Service {

    static final String ACTION_START = "com.buddyapps.majictile.BUTTON_START";
    static final String ACTION_STOP = "com.buddyapps.majictile.BUTTON_STOP";

    private static final String TAG = "MajicTile";
    private static final String CHANNEL = "button_watch";
    private static final int SERVICE_ID = 23;
    private static final int COUNTER_MAX = 8641;
    private static final ParcelUuid FEED = ParcelUuid.fromString("0000feed-0000-1000-8000-00805f9b34fb");
    /** The advertisement flag a Tile sets while its button is pressed. */
    private static final int FLAG_PRESSED = 0x01;
    /** The same tracker keeps marking its advert for a while after one press. */
    private static final long PRESS_COOLDOWN_MS = 20_000L;
    /** No scan result at all for this long means the platform has silently stopped our scan. */
    private static final long STALE_SCAN_MS = 120_000L;

    static volatile boolean running;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private BluetoothLeScanner scanner;
    private ScanCallback callback;
    private boolean scanning;
    /** When the scan started or last delivered a result, so a silently dropped scan gets restarted. */
    private volatile long lastScanActivity;

    /** One tracker's private IDs (sorted), so its advertisements can be recognized. */
    private static final class Track {
        final String name;
        final String uuid;
        final long[] ids;

        Track(String name, String uuid, long[] ids) {
            this.name = name;
            this.uuid = uuid;
            this.ids = ids;
        }
    }

    private List<Track> tracks = new ArrayList<>();
    /** Shared by this service and the left-behind watch's scans, which run in the same process. */
    private static final Map<String, Long> lastPress = new HashMap<>();
    private static volatile long lastIgnoredLog;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForegroundNotification();
        } catch (Throwable e) {
            // Android 14+ refuses a connected-device service without Bluetooth permission
            Log.w(TAG, "button watch could not start: " + e.getMessage());
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        reloadTiles();
        // the app asks for a fresh start every time it comes to the front: begin with a clean scan
        stopScan();
        startScan();
        handler.removeCallbacks(watchdog);
        handler.postDelayed(watchdog, 30_000L);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacks(watchdog);
        stopScan();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- scanning

    private void reloadTiles() {
        List<Track> list = new ArrayList<>();
        for (Tiles.Tile t : Tiles.load(this)) {
            if (t.authKey == null || t.authKey.isEmpty() || "null".equals(t.authKey)) continue;
            try {
                long[] table = privateIds(t.authKey, t.uuid);
                Arrays.sort(table);
                list.add(new Track(t.name, t.uuid, table));
            } catch (Exception e) {
                Log.w(TAG, "button watch key failed for " + t.name + ": " + e.getMessage());
            }
        }
        tracks = list;
        Log.i(TAG, "button watch: " + tracks.size() + " trackers");
    }

    @SuppressLint("MissingPermission")
    private void startScan() {
        if (scanning) return;
        if (!Perms.canScan(this)) {
            handler.postDelayed(this::startScan, 30_000L);
            return;
        }
        BluetoothLeScanner s;
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm == null || bm.getAdapter() == null || !bm.getAdapter().isEnabled()) {
                handler.postDelayed(this::startScan, 30_000L);
                return;
            }
            s = bm.getAdapter().getBluetoothLeScanner();
        } catch (Throwable e) {
            handler.postDelayed(this::startScan, 30_000L);
            return;
        }
        if (s == null) {
            handler.postDelayed(this::startScan, 30_000L);
            return;
        }
        callback = new ScanCallback() {
            @Override
            public void onScanResult(int type, ScanResult result) {
                lastScanActivity = System.currentTimeMillis();
                look(result);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                lastScanActivity = System.currentTimeMillis();
                for (ScanResult r : results) look(r);
            }

            @Override
            public void onScanFailed(int errorCode) {
                Log.w(TAG, "button watch scan failed: " + errorCode);
                stopScan();
                handler.postDelayed(ButtonWatchService.this::startScan, 30_000L);
            }
        };
        List<ScanFilter> filters = new ArrayList<>();
        filters.add(new ScanFilter.Builder().setServiceUuid(FEED).build());
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setReportDelay(0)
                .build();
        try {
            s.startScan(filters, settings, callback);
            scanner = s;
            scanning = true;
            lastScanActivity = System.currentTimeMillis();
            Log.i(TAG, "button watch scanning");
        } catch (Throwable e) {
            Log.w(TAG, "button watch could not scan: " + e.getMessage());
            scanning = false;
            handler.postDelayed(this::startScan, 30_000L);
        }
    }

    private void stopScan() {
        scanning = false;
        try {
            if (scanner != null && callback != null) scanner.stopScan(callback);
        } catch (Exception ignored) {
        }
        scanner = null;
        callback = null;
    }

    /**
     * Android sometimes drops a long-running scan without telling the app (a Bluetooth reset, a
     * scan quota), and the flag would still say it is running. If no result has arrived for two
     * minutes, throw the scan away and start a new one.
     */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            long now = System.currentTimeMillis();
            if (!scanning) {
                startScan();
            } else if (now - lastScanActivity > STALE_SCAN_MS) {
                Log.i(TAG, "button watch: no Bluetooth results for "
                        + ((now - lastScanActivity) / 1000L) + " s, restarting the scan");
                stopScan();
                startScan();
            }
            handler.postDelayed(this, 30_000L);
        }
    };

    // ---------------------------------------------------------------- the button

    private void look(ScanResult result) {
        try {
            ScanRecord rec = result.getScanRecord();
            byte[] sd = rec == null ? null : rec.getServiceData(FEED);
            if (sd == null || sd.length < 10 || sd[0] != 2) return;
            long pid = ByteBuffer.wrap(sd, 2, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
            Track track = null;
            for (Track t : tracks) {
                if (Arrays.binarySearch(t.ids, pid) >= 0) {
                    track = t;
                    break;
                }
            }
            if (track == null) return;
            // this scan runs all the time, so it also tells the left-behind watch what is here
            TileBle.noteHeard(this, track.uuid, result.getDevice().getAddress(), result.getRssi());
            buttonIfPressed(this, track.uuid, track.name, result.getRssi(),
                    (sd[1] & FLAG_PRESSED) != 0);
        } catch (Throwable e) {
            Log.w(TAG, "button watch line failed: " + e);
        }
    }

    /**
     * Ring the phone when an advertisement says its Tile's button is pressed. Called from this
     * service's own scan and from the left-behind watch's scan, so a press is still heard if one
     * scan is briefly quiet.
     */
    static void buttonIfPressed(Context ctx, String uuid, String name, int rssi, boolean pressed) {
        if (!pressed || !wanted(ctx)) return;
        try {
            long now = System.currentTimeMillis();
            // while this app rings that tracker itself, its advert looks the same: ignore it
            if (name.equals(TileBle.suppressName) && now < TileBle.suppressUntil) {
                if (now - lastIgnoredLog > 5000) {
                    lastIgnoredLog = now;
                    Log.i(TAG, "button: flag from " + name + " ignored, this app rang it itself (for "
                            + (TileBle.suppressUntil - now) / 1000 + " s more)");
                }
                return;
            }
            synchronized (lastPress) {
                Long was = lastPress.get(name);
                if (was != null && now - was < PRESS_COOLDOWN_MS) return;
                lastPress.put(name, now);
            }
            Log.i(TAG, "Tile button over Bluetooth: " + name + " rssi=" + rssi);
            boolean already = PhoneRinger.ringing;
            PhoneRinger.get(ctx).start(5 * 60_000L);
            if (already || !PhoneRinger.ringing) {
                Log.i(TAG, "confirm: no sound on " + name + ", the phone "
                        + (already ? "was already ringing" : "did not ring"));
            } else {
                TileBle.confirmButton(ctx, uuid, name);
            }
        } catch (Throwable e) {
            Log.w(TAG, "button ring failed: " + e);
        }
    }

    // ---------------------------------------------------------------- private ids

    /** Same derivation as TileBle, but only the IDs: a long[] to keep this service light. */
    private static long[] privateIds(String authKeyB64, String uuidHex) throws Exception {
        byte[] key = Base64.decode(authKeyB64, Base64.NO_WRAP);
        byte[] tileId = hex(uuidHex);
        byte[] seedMsg = new byte[32];
        System.arraycopy(tileId, 0, seedMsg, 0, Math.min(8, tileId.length));
        byte[] identity = "identity".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(identity, 0, seedMsg, 8, identity.length);
        byte[] seed = Arrays.copyOf(hmac(key, seedMsg), 16);

        long[] out = new long[COUNTER_MAX];
        byte[] msg = new byte[32];
        for (int c = 0; c < COUNTER_MAX; c++) {
            msg[0] = (byte) c;
            msg[1] = (byte) (c >> 8);
            msg[2] = (byte) (c >> 16);
            msg[3] = (byte) (c >> 24);
            byte[] h = hmac(seed, msg);
            out[c] = ByteBuffer.wrap(h, 0, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
        }
        return out;
    }

    private static byte[] hmac(byte[] key, byte[] msg) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(msg);
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    // ---------------------------------------------------------------- foreground

    private void startForegroundNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentTitle("Tile button ring is on")
                .setContentText("Press any Tile's button to ring this phone")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(SERVICE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(SERVICE_ID, n);
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Tile button ring",
                NotificationManager.IMPORTANCE_MIN);
        ch.setShowBadge(false);
        ch.setDescription("Listens for a Tile's button press over Bluetooth.");
        nm.createNotificationChannel(ch);
    }

    // ---------------------------------------------------------------- helpers for the app

    static boolean wanted(Context ctx) {
        return ctx.getSharedPreferences("magictile", Context.MODE_PRIVATE)
                .getBoolean("button_watch", true);
    }

    static void setWanted(Context ctx, boolean on) {
        ctx.getSharedPreferences("magictile", Context.MODE_PRIVATE)
                .edit().putBoolean("button_watch", on).apply();
        // a held link hides the tracker's advertisements, and with them its button press
        if (on) TileBle.disconnectAll();
        update(ctx);
    }

    /** Start or stop the watch to match the setting and the permissions the user has given. */
    static void update(Context ctx) {
        Intent i = new Intent(ctx, ButtonWatchService.class).setAction(ACTION_START);
        try {
            if (!wanted(ctx) || !Perms.canScan(ctx)) {
                // without Nearby devices a foreground scan service would not even start
                ctx.stopService(new Intent(ctx, ButtonWatchService.class));
            } else if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable e) {
            Log.w(TAG, "button watch start failed: " + e.getMessage());
        }
    }
}
