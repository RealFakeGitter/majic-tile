package com.buddyapps.majictile;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Base64;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Local Bluetooth link to Tile trackers: finds one by its rotating private ID, then authenticates
 * and rings it using the TOA/MEP protocol (port of the open-source tile-ble project).
 *
 * Everything here blocks; call it from a worker thread.
 */
final class TileBle {

    private static final String TAG = "MajicTile";

    interface Progress {
        void step(String text);
    }

    /** For work nobody watches: a Progress that swallows the step messages. */
    private static final Progress QUIET = text -> {
    };

    interface Stop {
        boolean stopped();
    }

    interface Signal {
        void onSignal(int rssi, String closeness);
    }

    static final class Found {
        BluetoothDevice device;
        int rssi;
    }

    static final class BleError extends Exception {
        BleError(String m) {
            super(m);
        }
    }

    static final UUID FEED = UUID.fromString("0000feed-0000-1000-8000-00805f9b34fb");
    private static final ParcelUuid FEED_PARCEL = new ParcelUuid(FEED);
    static final UUID MEP_COMMAND = UUID.fromString("9d410018-35d6-f4dd-ba60-e7bd8dc491c0");
    static final UUID MEP_RESPONSE = UUID.fromString("9d410019-35d6-f4dd-ba60-e7bd8dc491c0");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final int COUNTER_MAX = 8641;
    private static final byte VOLUME_MEDIUM = 2;
    private static final byte VOLUME_HIGH = 3;

    /** How long the Tile sounds to confirm a button press. */
    private static final int CONFIRM_MS = 1000;
    /** A confirmation later than this after the press would only confuse. */
    private static final long CONFIRM_LATEST_MS = 20_000L;
    /** The Tile may still mark its advertisement for a moment after the confirmation. */
    private static final long CONFIRM_QUIET_MS = 15_000L;

    // The SONG command (TOA command 5) and its answer (TOA response 7) share these first bytes.
    // Play = 2 and stop = 3, answered with the same number; 32 is a refusal. Sources: node-tile
    // (SongTransaction: 3 = TOA_SONG_RSP_STOP_OK), tile-wear / Boop (stop = {3}) and ha-tile
    // (SONG_TYPE_STOP = 3); Nordic's tile_song_module.h has the matching play() and stop().
    private static final int TOA_CMD_SONG = 5;
    private static final int TOA_RSP_ERROR = 5;
    private static final int TOA_RSP_SONG = 7;
    private static final int SONG_PLAY = 2;
    private static final int SONG_STOP = 3;
    private static final int SONG_ERROR = 32;

    // A connected Tile reports its button on the broadcast channel (CID 1, TOA_BROADCAST_CID in
    // Nordic's toa.h): 01 | 06 (TDT) | 02 (notify) | 00 single / 02 double | MIC[4]. Boop's tests
    // hold packets captured from a real Tile, node-tile reads the same codes. The MIC is not
    // checked: the worst a forged packet can do is stop a ring.
    private static final int BROADCAST_CID = 1;
    private static final int TOA_RSP_TDT = 6;
    private static final int TDT_NOTIFY = 2;
    private static final int PRESS_SINGLE = 0;
    private static final int PRESS_DOUBLE = 2;

    /**
     * While this app is ringing a tracker itself, the tracker also marks its advertisement, so the
     * button watch must not take that for a button press and ring the phone.
     */
    static volatile long suppressUntil;
    /** The tracker this app is ringing itself, if any. */
    static volatile String suppressName;

    private TileBle() {
    }

    // ---------------------------------------------------------------- discovering

    @SuppressLint("MissingPermission")
    private static BluetoothLeScanner scanner(Context ctx) throws BleError {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) throw new BleError("This phone has no Bluetooth.");
        if (!adapter.isEnabled()) throw new BleError("Bluetooth is off. Turn it on and try again.");
        BluetoothLeScanner s = adapter.getBluetoothLeScanner();
        if (s == null) throw new BleError("Bluetooth is not ready yet. Try again in a moment.");
        return s;
    }

    /** Scan until this tracker answers, then return it. Throws when it does not show up. */
    @SuppressLint("MissingPermission")
    static Found find(Context ctx, Tiles.Tile tile, long timeoutMs, Progress p) throws Exception {
        BluetoothLeScanner scanner = scanner(ctx);
        p.step("Preparing " + tile.name + " key\u2026");
        Map<Long, Integer> ids = privateIds(tile.authKey, tile.uuid);

        final CountDownLatch latch = new CountDownLatch(1);
        final Found found = new Found();
        ScanCallback cb = new ScanCallback() {
            @Override
            public void onScanResult(int type, ScanResult result) {
                match(result);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                for (ScanResult r : results) match(r);
            }

            @Override
            public void onScanFailed(int errorCode) {
                latch.countDown();
            }

            private void match(ScanResult result) {
                if (latch.getCount() == 0) return;
                Long pid = privateId(result.getScanRecord());
                if (pid == null || !ids.containsKey(pid)) return;
                found.device = result.getDevice();
                found.rssi = result.getRssi();
                latch.countDown();
            }
        };

        try {
            startScan(scanner, cb);
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new BleError("No " + tile.name + " nearby. Move closer and make sure the Tile app is not using it.");
            }
            if (found.device == null) throw new BleError("The scan could not start. Check Bluetooth permission.");
            p.step("Found " + tile.name + " at " + found.rssi + " dBm");
            return found;
        } finally {
            try {
                scanner.stopScan(cb);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * One short scan for a group of trackers, for the left-behind watch: returns the UUID of every
     * tracker heard in [ms] with its strongest RSSI. Never throws for "nothing heard".
     */
    @SuppressLint("MissingPermission")
    static Map<String, Integer> scanOnce(Context ctx, List<Tiles.Tile> tiles, long ms) {
        Map<String, Integer> out = new HashMap<>();
        if (tiles == null || tiles.isEmpty()) return out;
        BluetoothLeScanner scanner;
        try {
            scanner = scanner(ctx);
        } catch (BleError e) {
            return out;
        }
        // one private-ID table per tracker, with the tracker behind each id
        final Map<Long, Tiles.Tile> owner = new HashMap<>();
        for (Tiles.Tile t : tiles) {
            try {
                for (Long pid : privateIds(t.authKey, t.uuid).keySet()) owner.put(pid, t);
            } catch (Exception e) {
                android.util.Log.w("MajicTile", "watch key failed for " + t.name + ": " + e.getMessage());
            }
        }
        if (owner.isEmpty()) return out;
        final int[] adverts = {0};
        final int[] foreign = {0};
        ScanCallback cb = new ScanCallback() {
            @Override
            public void onScanResult(int type, ScanResult result) {
                match(result);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                for (ScanResult r : results) match(r);
            }

            private void match(ScanResult result) {
                ScanRecord rec = result.getScanRecord();
                byte[] sd = rec == null ? null : rec.getServiceData(FEED_PARCEL);
                if (sd == null) return;
                synchronized (out) {
                    adverts[0]++;
                }
                Long pid = privateId(rec);
                if (pid == null) return;
                Tiles.Tile tile = owner.get(pid);
                if (tile == null) {
                    synchronized (out) {
                        foreign[0]++;
                    }
                    return;
                }
                String uuid = tile.uuid;
                synchronized (out) {
                    Integer was = out.get(uuid);
                    if (was == null || result.getRssi() > was) out.put(uuid, result.getRssi());
                }
                rememberAddress(ctx, uuid, result.getDevice().getAddress());
                // the guard's scan also hears button presses, a second listener for the phone ring
                ButtonWatchService.buttonIfPressed(ctx, uuid, tile.name, result.getRssi(),
                        sd.length > 1 && (sd[1] & 0x01) != 0);
            }
        };
        try {
            startScan(scanner, cb);
            Thread.sleep(Math.max(500, ms));
        } catch (Throwable e) {
            android.util.Log.w("MajicTile", "watch scan: " + e.getMessage());
        } finally {
            try {
                scanner.stopScan(cb);
            } catch (Exception ignored) {
            }
        }
        synchronized (out) {
            StringBuilder detail = new StringBuilder();
            for (Tiles.Tile t : tiles) {
                Integer r = out.get(t.uuid);
                if (detail.length() > 0) detail.append(", ");
                detail.append(t.name).append(r == null ? " \u2014" : " " + r + " dBm");
            }
            Log.i(TAG, "watch scan: " + adverts[0] + " adverts, " + foreign[0]
                    + " other, heard " + out.size() + " of " + tiles.size() + " (" + detail + ")");
            return new HashMap<>(out);
        }
    }

    /** Listen until stopped (or [maxMs]) and report the signal as it changes, for "how close is it". */
    @SuppressLint("MissingPermission")
    static void measure(Context ctx, Tiles.Tile tile, long maxMs, Progress p, Stop stop, Signal signal) throws Exception {
        Ringer linked = linkedRinger(ctx, tile.uuid);
        if (linked != null) {
            try {
                measureLinked(ctx, tile, linked, maxMs, p, stop, signal);
                return;
            } catch (Exception e) {
                // the link went away while walking around: drop it and fall back to scanning
                dropLink(tile.uuid, linked);
            }
        }
        BluetoothLeScanner scanner = scanner(ctx);
        p.step("Listening for " + tile.name + "\u2026");
        Map<Long, Integer> ids = privateIds(tile.authKey, tile.uuid);

        final int[] best = {Integer.MIN_VALUE};
        final int[] current = {Integer.MIN_VALUE};
        ScanCallback cb = new ScanCallback() {
            @Override
            public void onScanResult(int type, ScanResult result) {
                match(result);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                for (ScanResult r : results) match(r);
            }

            private void match(ScanResult result) {
                Long pid = privateId(result.getScanRecord());
                if (pid == null || !ids.containsKey(pid)) return;
                int rssi = result.getRssi();
                current[0] = rssi;
                if (rssi > best[0]) best[0] = rssi;
                rememberAddress(ctx, tile.uuid, result.getDevice().getAddress());
            }
        };

        long end = System.currentTimeMillis() + maxMs;
        try {
            startScan(scanner, cb);
            int lastShown = Integer.MIN_VALUE;
            long lastAt = 0;
            while (!stop.stopped() && System.currentTimeMillis() < end) {
                Thread.sleep(120);
                int rssi = current[0];
                long now = System.currentTimeMillis();
                if (rssi != Integer.MIN_VALUE && (rssi != lastShown || now - lastAt > 600)) {
                    lastShown = rssi;
                    lastAt = now;
                    signal.onSignal(rssi, closeness(rssi));
                }
            }
        } finally {
            try {
                scanner.stopScan(cb);
            } catch (Exception ignored) {
            }
        }
        if (best[0] == Integer.MIN_VALUE) {
            throw new BleError(tile.name + " is not in range. Move closer and try again.");
        }
        signal.onSignal(best[0], closeness(best[0]));
    }

    /** Read the signal from an already connected tracker: no scan, so it answers at once. */
    private static void measureLinked(Context ctx, Tiles.Tile tile, Ringer r, long maxMs, Progress p,
                                      Stop stop, Signal signal) throws Exception {
        p.step("Listening on the open link to " + tile.name + "\u2026");
        long end = System.currentTimeMillis() + maxMs;
        while (!stop.stopped() && System.currentTimeMillis() < end) {
            int rssi = r.readRssi(1500);
            if (rssi != Integer.MIN_VALUE) signal.onSignal(rssi, closeness(rssi));
            markUsed(tile.uuid);
            long left = end - System.currentTimeMillis();
            if (left > 0) Thread.sleep(Math.min(500L, left));
        }
        releaseAfterUse(ctx, tile.uuid);
    }

    /**
     * Debug: listen to every advertisement a known tracker sends, unfiltered, and log the raw
     * bytes. Used to find out what a Tile broadcasts when its button is pressed, so the phone can
     * ring without the Tile app listening for it.
     */
    @SuppressLint("MissingPermission")
    static int sniff(Context ctx, List<Tiles.Tile> tiles, long ms, Progress p) throws Exception {
        BluetoothLeScanner scanner = scanner(ctx);
        final Map<Long, String> owner = new HashMap<>();
        for (Tiles.Tile t : tiles) {
            try {
                for (Long pid : privateIds(t.authKey, t.uuid).keySet()) owner.put(pid, t.name);
            } catch (Exception e) {
                android.util.Log.w("MajicTile", "sniff key failed for " + t.name + ": " + e.getMessage());
            }
        }
        p.step("Listening for Tile button presses for " + (ms / 1000) + " s\u2026");

        final java.util.Set<String> mine = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
        final Map<String, String> lastSd = new HashMap<>();
        final Map<String, Long> lastAt = new HashMap<>();
        final int[] count = {0};

        ScanCallback cb = new ScanCallback() {
            @Override
            public void onScanResult(int type, ScanResult result) {
                take(result);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                for (ScanResult r : results) take(r);
            }

            private void take(ScanResult result) {
                try {
                    ScanRecord rec = result.getScanRecord();
                    Long pid = privateId(rec);
                    String addr = result.getDevice().getAddress();
                    String who = pid == null ? null : owner.get(pid);
                    if (who != null) mine.add(addr);
                    if (who == null && !mine.contains(addr)) return;

                    byte[] sd = rec == null ? null : rec.getServiceData(FEED_PARCEL);
                    byte[] raw = rec == null ? null : rec.getBytes();
                    String sdHex = sd == null ? "-" : hexOut(sd);
                    String key = who == null ? addr : who;
                    long now = System.currentTimeMillis();
                    synchronized (lastSd) {
                        String was = lastSd.get(key);
                        Long at = lastAt.get(key);
                        // log a change at once; the same advert again only every 5 s
                        if (sdHex.equals(was) && at != null && now - at < 5000) return;
                        lastSd.put(key, sdHex);
                        lastAt.put(key, now);
                        count[0]++;
                    }
                    StringBuilder sb = new StringBuilder("SNIFF ");
                    sb.append(who == null ? "addr-only" : who);
                    sb.append(" addr=").append(addr);
                    sb.append(" rssi=").append(result.getRssi());
                    sb.append(" conn=").append(result.isConnectable() ? 1 : 0);
                    if (sd != null) {
                        sb.append(" sd=").append(sdHex);
                        if (sd.length > 1) sb.append(" flags=0x").append(String.format("%02X", sd[1]));
                    } else {
                        sb.append(" sd=-");
                    }
                    sb.append(" raw=").append(raw == null ? "-" : hexOut(raw));
                    android.util.Log.i("MajicTile", sb.toString());
                } catch (Throwable t) {
                    android.util.Log.w("MajicTile", "sniff line failed: " + t);
                }
            }
        };

        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build();
        try {
            scanner.startScan(null, settings, cb);
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) Thread.sleep(200);
        } finally {
            try {
                scanner.stopScan(cb);
            } catch (Exception ignored) {
            }
        }
        p.step("Sniff finished: " + count[0] + " advertisements logged.");
        return count[0];
    }

    static String hexOut(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            int v = x & 0xff;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    @SuppressLint("MissingPermission")
    private static void startScan(BluetoothLeScanner scanner, ScanCallback cb) {
        ScanFilter filter = new ScanFilter.Builder().setServiceUuid(FEED_PARCEL).build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        scanner.startScan(java.util.Collections.singletonList(filter), settings, cb);
    }

    static String closeness(int rssi) {
        if (rssi > -55) return "right here";
        if (rssi > -70) return "very close";
        if (rssi > -82) return "a few metres away";
        if (rssi > -92) return "far, keep looking";
        return "barely in range";
    }

    /** privateId from the Tile advertisement (service data 0xFEED, version 2). */
    private static Long privateId(ScanRecord rec) {
        if (rec == null) return null;
        byte[] sd = rec.getServiceData(FEED_PARCEL);
        if (sd == null || sd.length < 10 || sd[0] != 2) return null;
        return ByteBuffer.wrap(sd, 2, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
    }

    /** All private IDs of one tracker's cycle: HMAC(authKey, tileId + "identity") then counters. */
    static Map<Long, Integer> privateIds(String authKeyB64, String uuidHex) throws Exception {
        byte[] key = Base64.decode(authKeyB64, Base64.NO_WRAP);
        byte[] tileId = hex(uuidHex);
        byte[] seedMsg = new byte[32];
        System.arraycopy(tileId, 0, seedMsg, 0, Math.min(8, tileId.length));
        byte[] identity = "identity".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(identity, 0, seedMsg, 8, identity.length);
        byte[] seed = Arrays.copyOf(hmac(key, seedMsg), 16);

        Map<Long, Integer> map = new HashMap<>(COUNTER_MAX * 2);
        byte[] msg = new byte[32];
        for (int c = 0; c < COUNTER_MAX; c++) {
            msg[0] = (byte) (c & 0xff);
            msg[1] = (byte) ((c >> 8) & 0xff);
            msg[2] = (byte) ((c >> 16) & 0xff);
            msg[3] = (byte) ((c >> 24) & 0xff);
            byte[] h = hmac(seed, msg);
            long v = ByteBuffer.wrap(h, 0, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
            map.put(v, c);
        }
        return map;
    }

    // ---------------------------------------------------------------- ringing

    /** Default keep-alive when the user has not chosen a setting. */
    static final long KEEP_DEFAULT_MS = 3 * 60 * 1000L;

    // ---------------------------------------------------------------- what was heard

    private static final Map<String, Long> HEARD = new HashMap<>();
    private static final Map<String, Integer> HEARD_RSSI = new HashMap<>();
    private static final Map<String, String> ADDRESSES = new HashMap<>();

    /** The button watch hears every advertisement: note it, so the left-behind watch can use it. */
    static void noteHeard(Context ctx, String uuid, String address, int rssi) {
        long now = System.currentTimeMillis();
        synchronized (HEARD) {
            HEARD.put(uuid, now);
            HEARD_RSSI.put(uuid, rssi);
        }
        rememberAddress(ctx, uuid, address);
    }

    static boolean heardWithin(String uuid, long ms) {
        long ago = heardAgo(uuid);
        return ago >= 0 && ago <= ms;
    }

    /** How long since the always-on button scan heard this tracker, or -1 when it never did. */
    static long heardAgo(String uuid) {
        synchronized (HEARD) {
            Long at = HEARD.get(uuid);
            return at == null ? -1 : System.currentTimeMillis() - at;
        }
    }

    /** The signal of the last advertisement the button scan heard, or a very low value. */
    static int heardRssi(String uuid) {
        synchronized (HEARD) {
            Integer r = HEARD_RSSI.get(uuid);
            return r == null ? -127 : r;
        }
    }

    /** A tracker keeps its (random but fixed) address until it restarts, so a link can skip the scan. */
    static String cachedAddress(Context ctx, String uuid) {
        synchronized (ADDRESSES) {
            String a = ADDRESSES.get(uuid);
            if (a != null) return a;
        }
        String a = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("addr_" + uuid, null);
        if (a != null && !a.isEmpty()) {
            synchronized (ADDRESSES) {
                ADDRESSES.put(uuid, a);
            }
            return a;
        }
        return null;
    }

    static void rememberAddress(Context ctx, String uuid, String address) {
        if (uuid == null || address == null || address.isEmpty()) return;
        synchronized (ADDRESSES) {
            if (address.equals(ADDRESSES.get(uuid))) return;
            ADDRESSES.put(uuid, address);
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString("addr_" + uuid, address).apply();
    }
    private static final String PREFS = "magictile";
    private static final String KEY_KEEP = "keep_ms";
    private static final Object LINK_LOCK = new Object();
    private static final Map<String, Link> LINKS = new HashMap<>();
    private static final Handler LINK_TIMER = new Handler(Looper.getMainLooper());

    /**
     * The user's choice: 0 closes the link after every use, -1 keeps it until the app or Bluetooth
     * ends, and a positive number is how many milliseconds it may sit idle before closing.
     */
    static long keepMs(Context ctx) {
        // With the Tile-button ring on, never keep a link open between uses: a connected tracker
        // stops advertising, so its button press would never reach ButtonWatchService.
        if (ButtonWatchService.wanted(ctx)) return 0;
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(KEY_KEEP, KEEP_DEFAULT_MS);
    }

    /** 0 and -1 mean the same to the idle timer: no timed idle closing. */
    private static long idleFor(long keep) {
        return keep <= 0 ? Long.MAX_VALUE : keep;
    }

    private static boolean expired(Link l, long now) {
        return l.idleMs != Long.MAX_VALUE && now - l.lastUsed >= l.idleMs;
    }

    /** One tracker's open, authenticated link, kept between rings so nothing has to be redone. */
    private static final class Link {
        final Ringer ringer;
        volatile long lastUsed;
        volatile long idleMs;

        Link(Ringer ringer, long idleMs) {
            this.ringer = ringer;
            this.lastUsed = System.currentTimeMillis();
            this.idleMs = idleMs;
        }
    }

    private static final Runnable IDLE_CLOSER = new Runnable() {
        @Override
        public void run() {
            closeIdleLinks();
            scheduleNextClose();
        }
    };

    /** True when this tracker is still connected, without changing how long the link may sit idle.
     * The left-behind watch asks often and must not keep a link open forever just by looking.
     */
    static boolean linkedNow(String uuid) {
        synchronized (LINK_LOCK) {
            Link l = LINKS.get(uuid);
            if (l == null) return false;
            if (l.ringer.isAlive()) return true;
            LINKS.remove(uuid);
            l.ringer.close();
            return false;
        }
    }

    /** A tracker this close is really with you; a faint signal from far away is not. */
    static final int NEAR_RSSI = -85;

    /** The last signal read on this tracker's open link, or Integer.MIN_VALUE when unknown. */
    static int linkedRssi(String uuid) {
        synchronized (LINK_LOCK) {
            Link l = LINKS.get(uuid);
            return l == null ? Integer.MIN_VALUE : l.ringer.lastRssi;
        }
    }

    /** Take the kept link out of the map (the caller closes it), so a fresh connect can be made. */
    private static Ringer takeLink(String uuid) {
        synchronized (LINK_LOCK) {
            Link l = LINKS.remove(uuid);
            return l == null ? null : l.ringer;
        }
    }

    /** True when this tracker is still connected, so a ring or find starts at once. */
    static boolean isLinked(Context ctx, String uuid) {
        long keep = keepMs(ctx);
        synchronized (LINK_LOCK) {
            Link l = LINKS.get(uuid);
            if (l == null) return false;
            l.idleMs = idleFor(keep);
            if (l.ringer.isAlive() && !expired(l, System.currentTimeMillis())) return true;
            LINKS.remove(uuid);
            l.ringer.close();
            return false;
        }
    }

    private static void closeIdleLinks() {
        List<Ringer> close = new ArrayList<>();
        synchronized (LINK_LOCK) {
            long now = System.currentTimeMillis();
            java.util.Iterator<Map.Entry<String, Link>> it = LINKS.entrySet().iterator();
            while (it.hasNext()) {
                Link l = it.next().getValue();
                if (!l.ringer.isAlive() || expired(l, now)) {
                    if (l.ringer.isAlive()) close.add(l.ringer);
                    it.remove();
                }
            }
        }
        for (Ringer r : close) r.close();
    }

    /** Arm the one timer for the link that expires first, so links close without any polling. */
    private static void scheduleNextClose() {
        LINK_TIMER.removeCallbacks(IDLE_CLOSER);
        long now = System.currentTimeMillis();
        long next = Long.MAX_VALUE;
        synchronized (LINK_LOCK) {
            for (Link l : LINKS.values()) {
                if (l.idleMs == Long.MAX_VALUE) continue;
                long left = l.idleMs - (now - l.lastUsed);
                if (left < next) next = left;
            }
        }
        if (next == Long.MAX_VALUE) return; // nothing timed: connect until app/Bluetooth ends
        LINK_TIMER.postDelayed(IDLE_CLOSER, Math.max(1000L, next + 1000L));
    }

    /** Note that a link is in use right now, without touching the prefs on every loop pass. */
    private static void markUsed(String uuid) {
        synchronized (LINK_LOCK) {
            Link l = LINKS.get(uuid);
            if (l != null) l.lastUsed = System.currentTimeMillis();
        }
    }

    private static void touch(Context ctx, String uuid) {
        long keep = keepMs(ctx);
        synchronized (LINK_LOCK) {
            Link l = LINKS.get(uuid);
            if (l == null) return;
            l.idleMs = idleFor(keep);
            l.lastUsed = System.currentTimeMillis();
        }
        scheduleNextClose();
    }

    /** Called when a ring or find ends: close at once when "off", otherwise restart the idle clock. */
    private static void releaseAfterUse(Context ctx, String uuid) {
        if (keepMs(ctx) == 0) {
            Ringer r = null;
            synchronized (LINK_LOCK) {
                Link l = LINKS.remove(uuid);
                if (l != null) r = l.ringer;
            }
            if (r != null) r.close();
            scheduleNextClose();
            return;
        }
        touch(ctx, uuid);
    }

    /** Close every link at once (the setting's "Disconnect now"). */
    static void disconnectAll() {
        List<Ringer> close = new ArrayList<>();
        synchronized (LINK_LOCK) {
            for (Link l : LINKS.values()) close.add(l.ringer);
            LINKS.clear();
        }
        for (Ringer r : close) r.close();
        scheduleNextClose();
    }

    /** Forget a link that just failed, so the next try scans and connects afresh. */
    private static void dropLink(String uuid, Ringer r) {
        synchronized (LINK_LOCK) {
            Link l = LINKS.get(uuid);
            if (l != null && l.ringer == r) LINKS.remove(uuid);
        }
        r.close();
        scheduleNextClose();
    }

    /** The open link for this tracker, or null after dropping one that has gone away. */
    private static Ringer linkedRinger(Context ctx, String uuid) {
        long keep = keepMs(ctx);
        synchronized (LINK_LOCK) {
            Link l = LINKS.get(uuid);
            if (l == null) return null;
            l.idleMs = idleFor(keep);
            long now = System.currentTimeMillis();
            if (l.ringer.isAlive() && !expired(l, now)) {
                l.lastUsed = now;
                return l.ringer;
            }
            LINKS.remove(uuid);
            Log.i(TAG, "link: " + shortId(uuid) + " no longer usable ("
                    + (l.ringer.isAlive() ? "idle " + (now - l.lastUsed) / 1000 + " s"
                    : "tracker disconnected") + ")");
            l.ringer.close();
            return null;
        }
    }

    private static String shortId(String uuid) {
        return uuid == null ? "?" : uuid.length() <= 6 ? uuid : uuid.substring(0, 6);
    }

    private static String shortAddress(String address) {
        return address == null || address.length() < 5 ? "?"
                : "\u2026" + address.substring(address.length() - 5);
    }

    /**
     * An open, authenticated link to this tracker: the kept one when it is still up, else a new
     * scan, connect and handshake. Callers keep the link for the next operation.
     */
    private static Ringer acquire(Context ctx, Tiles.Tile tile, Progress p) throws Exception {
        return acquire(ctx, tile, 25000, p);
    }

    /**
     * One operation per tracker at a time: a prefetch and a Find for the same tile must not open
     * two connections to it.
     */
    private static final Map<String, Object> OP_LOCKS = new HashMap<>();

    private static Object opLock(String uuid) {
        synchronized (OP_LOCKS) {
            Object o = OP_LOCKS.get(uuid);
            if (o == null) {
                o = new Object();
                OP_LOCKS.put(uuid, o);
            }
            return o;
        }
    }

    /** Open the link quietly while the app is in front, so Find and Ring start at once. */
    static void prefetch(Context ctx, Tiles.Tile tile) {
        if (keepMs(ctx) == 0) return;
        synchronized (opLock(tile.uuid)) {
            if (linkedRinger(ctx, tile.uuid) != null) return;
            String addr = cachedAddress(ctx, tile.uuid);
            if (addr == null) return;
            try {
                Ringer r = new Ringer(ctx, addr, tile.authKey, tile.tdt, QUIET);
                r.connect(8000);
                try {
                    r.authenticate();
                } catch (Exception e) {
                    r.close();
                    throw e;
                }
                keepLink(ctx, tile.uuid, r);
                Log.i(TAG, "link: ready in advance for " + tile.name);
            } catch (Throwable e) {
                Log.i(TAG, "link: not ready in advance for " + tile.name + ": " + e.getMessage());
            }
        }
    }

    private static Ringer acquire(Context ctx, Tiles.Tile tile, long scanMs, Progress p)
            throws Exception {
        synchronized (opLock(tile.uuid)) {
            return acquireLocked(ctx, tile, scanMs, p);
        }
    }

    private static Ringer acquireLocked(Context ctx, Tiles.Tile tile, long scanMs, Progress p)
            throws Exception {
        Ringer have = linkedRinger(ctx, tile.uuid);
        if (have != null) {
            Log.i(TAG, "link: reusing the open link to " + tile.name);
            p.step("Using the open link to " + tile.name + "\u2026");
            scheduleNextClose();
            return have;
        }
        // the tracker keeps its address: reconnect straight to it, no scan needed
        String known = cachedAddress(ctx, tile.uuid);
        if (known != null) {
            try {
                Log.i(TAG, "link: connecting to the known address of " + tile.name);
                p.step("Connecting to " + tile.name + "\u2026");
                Ringer r = new Ringer(ctx, known, tile.authKey, tile.tdt, p);
                r.connect(8000);
                try {
                    r.authenticate();
                } catch (Exception e) {
                    r.close();
                    throw e;
                }
                keepLink(ctx, tile.uuid, r);
                Log.i(TAG, "link: authenticated " + tile.name + " at its known address");
                return r;
            } catch (Exception e) {
                Log.i(TAG, "link: known address failed for " + tile.name + ": " + e.getMessage());
            }
        }
        Log.i(TAG, "link: scanning for " + tile.name + ", then authenticating");
        Found f = find(ctx, tile, scanMs, p);
        rememberAddress(ctx, tile.uuid, f.device.getAddress());
        p.step("Connecting to " + tile.name + "\u2026");
        Ringer r = new Ringer(ctx, f.device.getAddress(), tile.authKey, tile.tdt, p);
        r.connect();
        try {
            r.authenticate();
        } catch (Exception e) {
            r.close();
            throw e;
        }
        keepLink(ctx, tile.uuid, r);
        Log.i(TAG, "link: authenticated " + tile.name);
        return r;
    }

    private static void keepLink(Context ctx, String uuid, Ringer r) {
        synchronized (LINK_LOCK) {
            Link old = LINKS.put(uuid, new Link(r, idleFor(keepMs(ctx))));
            if (old != null) old.ringer.close();
        }
        scheduleNextClose();
    }

    /**
     * Is this tracker really here? Tries its open link, else connects and finishes the handshake.
     * The left-behind watch uses this instead of trusting advertisements alone: a tracker that is
     * connected to the phone (or to another app) stops advertising, so a quiet scan proves nothing.
     */
    static boolean verifyNearby(Context ctx, Tiles.Tile tile, long scanMs, String why) {
        try {
            // a kept link can still look alive after the tracker is gone, so prove it with a fresh
            // connect and handshake: only an answer from the tracker itself counts as "here"
            Ringer old = takeLink(tile.uuid);
            if (old != null) old.close();
            Ringer r = acquire(ctx, tile, scanMs, QUIET);
            int rssi = Integer.MIN_VALUE;
            try {
                rssi = r.readRssi(4000);
            } catch (Throwable ignored) {
                // answered the handshake but the signal could not be read: count it as here
            }
            boolean near = rssi == Integer.MIN_VALUE || rssi >= NEAR_RSSI;
            Log.i(TAG, "presence: " + tile.name + (near ? " answered at " : " answered weakly at ")
                    + rssi + " dBm \u2014 " + why);
            // the check is done: let the tracker advertise again, so its button can ring the phone
            if (r != null) dropLink(tile.uuid, r);
            return near;
        } catch (Throwable e) {
            Log.i(TAG, "presence: " + tile.name + " did not answer \u2014 " + why + ": "
                    + e.getMessage());
            return false;
        }
    }

    /** Find the tracker, then ring it loudly. The link stays open for the next ring. */
    static void ring(Context ctx, Tiles.Tile tile, int seconds, Progress p) throws Exception {
        Ringer r = acquire(ctx, tile, p);
        suppressUntil = System.currentTimeMillis() + seconds * 1000L + 60_000L;
        suppressName = tile.name;
        try {
            p.step("Ringing " + tile.name + "\u2026");
            r.ring(VOLUME_HIGH, seconds, true);
            Thread.sleep(seconds * 1000L + 1500L);
        } catch (Exception e) {
            dropLink(tile.uuid, r);
            throw e;
        } finally {
            releaseAfterUse(ctx, tile.uuid);
        }
        p.step(tile.name + " is ringing.");
    }

    /**
     * Ring again and again until [stop] says the tracker was found or its own button is pressed,
     * then tell the tracker to be quiet. Stays connected, so each new ring starts at once and
     * nothing is lost between repeats. True when the button ended it.
     */
    static boolean ringLoop(Context ctx, Tiles.Tile tile, int seconds, Progress p, Stop stop) throws Exception {
        Ringer r = acquire(ctx, tile, p);
        boolean announced = false;
        r.pressed = false;
        try {
            while (!stop.stopped() && !r.pressed) {
                suppressUntil = System.currentTimeMillis() + 60_000L;
                suppressName = tile.name;
                r.ring(VOLUME_HIGH, seconds, false);
                markUsed(tile.uuid);
                if (!announced) {
                    announced = true;
                    p.step("Ringing " + tile.name + "\u2026 tap \"Found it\" or press its "
                            + "button when you have it.");
                }
                long until = System.currentTimeMillis() + seconds * 1000L - 250L;
                while (System.currentTimeMillis() < until && !stop.stopped() && !r.pressed) {
                    r.pump(100);
                }
            }
            boolean byButton = r.pressed;
            Log.i(TAG, "stop: asked to stop ringing " + tile.name
                    + (byButton ? " by its button" : " by Found it"));
            if (byButton) p.step("Button pressed on " + tile.name + ", stopping the ring\u2026");
            return byButton;
        } catch (BleError e) {
            dropLink(tile.uuid, r); // the link is broken: nothing left to send a stop over
            throw e;
        } finally {
            // the repeat loop is over, but the tracker still plays the melody it was given
            r.stopRing();
            releaseAfterUse(ctx, tile.uuid);
        }
    }

    /**
     * The phone rings because this tracker's button was pressed: connect briefly and let the
     * tracker sound for a moment, so whoever pressed it knows it worked. Returns at once.
     */
    static void confirmButton(Context context, String uuid, String name) {
        final Context ctx = context.getApplicationContext();
        final long pressedAt = System.currentTimeMillis();
        new Thread(() -> {
            // holding the lock keeps a Ring from the app waiting until this link is closed again
            synchronized (opLock(uuid)) {
                // with the button watch on, links are closed after every use: an open one is in use
                if (linkedNow(uuid)) {
                    Log.i(TAG, "confirm: skipped, the app is using the link to " + name);
                    return;
                }
                try {
                    confirmLocked(ctx, uuid, name, pressedAt);
                } catch (Throwable e) {
                    Log.w(TAG, "confirm: " + name + " could not be reached: " + e.getMessage());
                }
            }
        }, "tile-confirm").start();
    }

    private static void confirmLocked(Context ctx, String uuid, String name, long pressedAt)
            throws Exception {
        Tiles.Tile tile = null;
        for (Tiles.Tile t : Tiles.load(ctx)) if (uuid.equals(t.uuid)) tile = t;
        if (tile == null) {
            Log.w(TAG, "confirm: " + name + " is no longer in the app");
            return;
        }
        Log.i(TAG, "confirm: connecting to " + name);
        Ringer r = acquireLocked(ctx, tile, 8000, QUIET);
        try {
            long took = System.currentTimeMillis() - pressedAt;
            if (took > CONFIRM_LATEST_MS) {
                Log.i(TAG, "confirm: too late (" + took + " ms), no sound");
                return;
            }
            Log.i(TAG, "confirm: connected " + took + " ms after the press, sounding " + name);
            suppressName = name;
            suppressUntil = System.currentTimeMillis() + CONFIRM_QUIET_MS;
            // a Tile without TSD would play its whole melody: the stop command cuts it short
            r.ring(VOLUME_MEDIUM, 1, false);
            r.pump(CONFIRM_MS);
            boolean quiet = r.stopRing();
            suppressUntil = System.currentTimeMillis() + CONFIRM_QUIET_MS;
            Log.i(TAG, "confirm: done, stop " + (quiet ? "confirmed" : "not confirmed"));
        } finally {
            // always close it: a connected Tile does not advertise, so its next press would be lost
            dropLink(uuid, r);
        }
    }

    /** Blocking GATT client; one instance per connection. */
    private static final class Ringer {
        private final Context ctx;
        private final String address;
        private final byte[] authKey;
        private final byte[] expectedTdt;
        private final Progress progress;

        private BluetoothGatt gatt;
        private BluetoothGattCharacteristic cmdChar;
        private final Semaphore connected = new Semaphore(0);
        private final Semaphore opDone = new Semaphore(0);
        private final Semaphore mtuDone = new Semaphore(0);
        private final Semaphore rssiDone = new Semaphore(0);
        @SuppressWarnings("unused")
        private volatile int opStatus;
        private volatile int rssiValue = Integer.MIN_VALUE;
        /** The last signal read on this link, so "is it still with me" can weigh distance. */
        volatile int lastRssi = Integer.MIN_VALUE;
        private volatile boolean disconnected;
        private final LinkedBlockingQueue<int[]> frames = new LinkedBlockingQueue<>();
        private static final int[] CLOSED = new int[]{-1, 0};

        private final SecureRandom rnd = new SecureRandom();
        private final byte[] localToken = new byte[4];
        private Integer channelPrefix;
        private byte[] sessionKey;
        private long nonceA;
        private byte[] features;
        private boolean tdgDone;
        /** The tracker asks "still there?" now and then; without an answer it drops the link. */
        private final java.util.concurrent.atomic.AtomicBoolean heartbeatDue =
                new java.util.concurrent.atomic.AtomicBoolean();
        private volatile boolean beatRunning;
        /** When the last play command went out, to tell in the log how long a melody lasts. */
        private volatile long playedAt;
        /** The tracker's button was pressed on this link; ringLoop clears it before it starts. */
        volatile boolean pressed;

        Ringer(Context ctx, String address, String authKeyB64, String tdtB64, Progress p) {
            this.ctx = ctx;
            this.address = address;
            this.authKey = Base64.decode(authKeyB64, Base64.NO_WRAP);
            this.expectedTdt = (tdtB64 == null || tdtB64.isEmpty() || "null".equals(tdtB64))
                    ? null : Base64.decode(tdtB64, Base64.DEFAULT);
            this.progress = p;
            rnd.nextBytes(localToken);
        }

        private final BluetoothGattCallback callback = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connected.release();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    disconnected = true;
                    Log.i(TAG, "link: tracker ended the connection (status " + status + ", "
                            + shortAddress(address) + ")");
                    connected.release();
                    opDone.release();
                    frames.offer(CLOSED);
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt g, int status) {
                opStatus = status;
                opDone.release();
            }

            @Override
            public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                opStatus = status;
                opDone.release();
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                opStatus = status;
                opDone.release();
            }

            @Override
            public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
                mtuDone.release();
            }

            @Override
            public void onReadRemoteRssi(BluetoothGatt g, int rssi, int status) {
                rssiValue = status == BluetoothGatt.GATT_SUCCESS ? rssi : Integer.MIN_VALUE;
                rssiDone.release();
            }

            @Override
            @SuppressWarnings("deprecation")
            public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
                onNotify(c.getValue() == null ? new byte[0] : c.getValue());
            }

            @Override
            public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
                onNotify(value);
            }
        };

        private void onNotify(byte[] raw) {
            if (raw.length == 0) return;
            int prefix = raw[0] & 0xff;
            if (prefix == 0) {
                if (raw.length < 6) return;
                boolean allFf = true;
                for (int i = 1; i < 5; i++) if (raw[i] != (byte) 0xff) allFf = false;
                boolean isToken = Arrays.equals(Arrays.copyOfRange(raw, 1, 5), localToken);
                if (!allFf && !isToken) return;
                int[] f = new int[2 + Math.max(0, raw.length - 6)];
                f[0] = raw[5] & 0xff;
                for (int i = 6; i < raw.length; i++) f[i - 4] = raw[i] & 0xff;
                frames.offer(f);
            } else if (prefix == BROADCAST_CID) {
                if (raw.length >= 4 && isPress(raw[1], raw[2], raw[3])) {
                    notePress(raw[3], "broadcast");
                } else {
                    // without the last four bytes, the MIC
                    Log.i(TAG, "link: other broadcast message "
                            + hexOut(Arrays.copyOf(raw, Math.max(1, raw.length - 4))));
                }
            } else if (channelPrefix != null && prefix == channelPrefix && raw.length >= 2) {
                int len = raw.length - 2;
                int dataLen = len >= 4 ? len - 4 : len; // strip the 4 byte MIC
                int[] f = new int[2 + dataLen];
                f[0] = raw[1] & 0xff;
                for (int i = 0; i < dataLen; i++) f[2 + i] = raw[2 + i] & 0xff;
                // a heartbeat must be answered even while nobody is ringing or finding
                if (f[0] == 10 && dataLen >= 1 && f[2] == 3) heartbeatDue.set(true);
                if (dataLen >= 2 && isPress(f[0], f[2], f[3])) notePress(f[3], "own channel");
                frames.offer(f);
            }
        }

        private String sincePlay() {
            return playedAt == 0 ? "" : ", " + (System.currentTimeMillis() - playedAt)
                    + " ms after the last play";
        }

        private boolean isPress(int response, int type, int kind) {
            return response == TOA_RSP_TDT && type == TDT_NOTIFY
                    && (kind == PRESS_SINGLE || kind == PRESS_DOUBLE);
        }

        private void notePress(int kind, String where) {
            Log.i(TAG, "button: " + shortAddress(address) + " pressed while connected ("
                    + (kind == PRESS_DOUBLE ? "double" : "single") + ", " + where + ")" + sincePlay());
            pressed = true;
        }

        @SuppressLint("MissingPermission")
        void connect() throws Exception {
            connect(15000);
        }

        void connect(long timeoutMs) throws Exception {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
            if (adapter == null) throw new BleError("This phone has no Bluetooth.");
            BluetoothDevice dev = adapter.getRemoteDevice(address);
            gatt = dev.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE);
            if (!connected.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
                close();
                throw new BleError("Could not connect to the Tile.");
            }
            if (disconnected) throw new BleError("The Tile refused the connection.");
            BluetoothGatt g = gatt;
            if (g.requestMtu(64)) mtuDone.tryAcquire(3, TimeUnit.SECONDS);
            if (!g.discoverServices()) throw new BleError("Could not read the Tile's services.");
            awaitOp(15000, "services");
            android.bluetooth.BluetoothGattService svc = g.getService(FEED);
            if (svc == null) throw new BleError("This Tile does not offer the ring service.");
            cmdChar = svc.getCharacteristic(MEP_COMMAND);
            BluetoothGattCharacteristic rsp = svc.getCharacteristic(MEP_RESPONSE);
            if (cmdChar == null || rsp == null) throw new BleError("This Tile does not offer the ring service.");
            g.setCharacteristicNotification(rsp, true);
            BluetoothGattDescriptor cccd = rsp.getDescriptor(CCCD);
            if (cccd == null) throw new BleError("Notifications are not available on this Tile.");
            byte[] enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, enable);
            } else {
                cccd.setValue(enable);
                g.writeDescriptor(cccd);
            }
            awaitOp(5000, "notifications");
        }

        private void awaitOp(long ms, String what) throws Exception {
            if (!opDone.tryAcquire(ms, TimeUnit.MILLISECONDS)) throw new BleError("The Tile stopped answering (" + what + ").");
            if (disconnected) throw new BleError("The Tile disconnected.");
        }

        @SuppressLint("MissingPermission")
        private void write(byte[] frame) throws Exception {
            BluetoothGatt g = gatt;
            if (g == null) throw new BleError("Not connected.");
            boolean ok;
            int type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            if (Build.VERSION.SDK_INT >= 33) {
                ok = g.writeCharacteristic(cmdChar, frame, type) == android.bluetooth.BluetoothStatusCodes.SUCCESS;
            } else {
                cmdChar.setWriteType(type);
                cmdChar.setValue(frame);
                ok = g.writeCharacteristic(cmdChar);
            }
            if (!ok) throw new BleError("Writing to the Tile failed.");
            awaitOp(5000, "write");
        }

        @SuppressLint("MissingPermission")
        void close() {
            beatRunning = false;
            try {
                if (gatt != null) gatt.disconnect();
            } catch (Exception ignored) {
            }
            try {
                if (gatt != null) gatt.close();
            } catch (Exception ignored) {
            }
            gatt = null;
        }

        /** Still connected and ready to ring or measure without another scan and handshake? */
        boolean isAlive() {
            return gatt != null && !disconnected;
        }

        @SuppressLint("MissingPermission")
        int readRssi(long ms) throws Exception {
            BluetoothGatt g = gatt;
            if (g == null || disconnected) throw new BleError("The Tile disconnected.");
            rssiValue = Integer.MIN_VALUE;
            if (!g.readRemoteRssi()) return Integer.MIN_VALUE;
            rssiDone.tryAcquire(ms, TimeUnit.MILLISECONDS);
            if (rssiValue != Integer.MIN_VALUE) lastRssi = rssiValue;
            return rssiValue;
        }

        void ring(int volume, int seconds, boolean waitAck) throws Exception {
            byte[] data;
            if (supported("TSD")) {
                data = new byte[]{2, 1, (byte) volume, (byte) seconds};
            } else {
                data = new byte[]{2, 1, (byte) volume};
            }
            sendCid(TOA_CMD_SONG, data, waitAck ? TOA_RSP_SONG : -1, 10000);
            playedAt = System.currentTimeMillis();
            Log.i(TAG, "ring: play sent to " + shortAddress(address)
                    + (data.length > 3 ? ", " + seconds + " s" : ", whole melody (no TSD)"));
        }

        /**
         * Silence the tracker now, whatever it is playing. True when it confirmed. Never throws:
         * it runs while a ring is being wound up, where a failure must not hide the real result.
         */
        boolean stopRing() {
            if (!isAlive()) {
                Log.i(TAG, "stop: not sent, the link to " + shortAddress(address) + " is gone");
                return false;
            }
            // closing the app interrupts this thread, and the stop has to go out all the same
            boolean interrupted = Thread.interrupted();
            try {
                pump(0);
                for (int attempt = 1; attempt <= 2; attempt++) {
                    long sent = System.currentTimeMillis();
                    Log.i(TAG, "stop: sending the stop command to " + shortAddress(address)
                            + " (try " + attempt + ")");
                    sendCid(TOA_CMD_SONG, new byte[]{SONG_STOP}, -1, 0);
                    int answer = waitSong(SONG_STOP, 1500);
                    if (answer == SONG_STOP) {
                        Log.i(TAG, "stop: the Tile confirmed it after "
                                + (System.currentTimeMillis() - sent) + " ms");
                        return true;
                    }
                    if (answer == SONG_ERROR) {
                        Log.w(TAG, "stop: the Tile refused the stop command");
                        return false;
                    }
                }
                Log.w(TAG, "stop: the Tile did not answer the stop command");
            } catch (InterruptedException e) {
                interrupted = true;
                Log.w(TAG, "stop: interrupted while waiting for the Tile");
            } catch (Exception e) {
                Log.w(TAG, "stop: failed: " + e.getMessage());
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            return false;
        }

        /** Read what the tracker sends for [ms] (0: only what is already here) and react to it. */
        void pump(long ms) throws Exception {
            long end = System.currentTimeMillis() + ms;
            while (true) {
                long left = Math.max(0, end - System.currentTimeMillis());
                int[] f = frames.poll(left, TimeUnit.MILLISECONDS);
                if (f == null) return;
                if (f[0] == -1) throw new BleError("The Tile disconnected.");
                unsolicited(f);
            }
        }

        /** Wait for the SONG answer [want] or a refusal; -1 when neither came in time. */
        private int waitSong(int want, long timeoutMs) throws Exception {
            long end = System.currentTimeMillis() + timeoutMs;
            while (true) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return -1;
                int[] f = frames.poll(left, TimeUnit.MILLISECONDS);
                if (f == null) return -1;
                if (f[0] == -1) throw new BleError("The Tile disconnected.");
                unsolicited(f);
                if (f[0] == TOA_RSP_SONG && f.length > 2 && (f[2] == want || f[2] == SONG_ERROR)) {
                    return f[2];
                }
            }
        }

        private int[] waitFor(int prefix, long timeoutMs) throws Exception {
            long end = System.currentTimeMillis() + timeoutMs;
            while (true) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) throw new BleError("The Tile did not answer.");
                int[] f = frames.poll(left, TimeUnit.MILLISECONDS);
                if (f == null) continue;
                if (f[0] == -1) throw new BleError("The Tile disconnected.");
                if (f[0] == prefix) return payload(f);
                unsolicited(f);
            }
        }

        private void unsolicited(int[] f) throws Exception {
            if (f[0] == TOA_RSP_SONG && f.length > 2) {
                String what = f[2] == SONG_PLAY ? "playing" : f[2] == SONG_STOP ? "stopped"
                        : f[2] == SONG_ERROR ? "refused" : "code " + f[2];
                Log.i(TAG, "song: the Tile says " + what + sincePlay());
            }
            if (f[0] == TOA_RSP_ERROR) {
                Log.w(TAG, "link: the Tile reports an error, code " + (f.length > 2 ? f[2] : -1));
            }
            if (f[0] == 12 && f.length > 2 && f[2] == 1) tdgDone = true;              // TDG, last chunk
            if (f[0] == 10 && f.length > 2 && f[2] == 3) {                            // TKA check
                heartbeatDue.set(false);
                sendCid(8, new byte[]{3}, -1, 0);
            }
        }

        private byte[] sendPreAuth(int prefix, byte[] data, int waitPrefix) throws Exception {
            byte[] frame = new byte[6 + data.length];
            frame[0] = 0;
            System.arraycopy(localToken, 0, frame, 1, 4);
            frame[5] = (byte) prefix;
            System.arraycopy(data, 0, frame, 6, data.length);
            write(frame);
            return waitPrefix < 0 ? null : toBytes(waitFor(waitPrefix, 10000));
        }

        private synchronized byte[] sendCid(int prefix, byte[] data, int waitPrefix, long timeoutMs)
                throws Exception {
            nonceA++;
            byte[] payload = new byte[1 + data.length];
            payload[0] = (byte) prefix;
            System.arraycopy(data, 0, payload, 1, data.length);
            byte[] msg = new byte[11 + payload.length];
            System.arraycopy(longLe(nonceA), 0, msg, 0, 8);
            msg[8] = 1;
            msg[9] = (byte) payload.length;
            System.arraycopy(payload, 0, msg, 10, payload.length);
            byte[] mic = Arrays.copyOf(hmac(sessionKey, msg), 4);
            byte[] frame = new byte[1 + payload.length + 4];
            frame[0] = (byte) (channelPrefix & 0xff);
            System.arraycopy(payload, 0, frame, 1, payload.length);
            System.arraycopy(mic, 0, frame, 1 + payload.length, 4);
            write(frame);
            return waitPrefix < 0 ? null : toBytes(waitFor(waitPrefix, timeoutMs));
        }

        void authenticate() throws Exception {
            progress.step("Authenticating with " + "the Tile\u2026");
            byte[] availB = sendPreAuth(19, new byte[]{1}, 20);
            int avail = (availB != null && availB.length > 0) ? availB[0] & 0xff : 0;
            int[][] tdi = {{0, 2}, {1, 3}, {2, 4}, {3, 5}};
            for (int[] f : tdi) {
                if ((avail & (1 << f[0])) != 0) sendPreAuth(19, new byte[]{(byte) f[1]}, 20);
            }

            byte[] randA = new byte[14];
            rnd.nextBytes(randA);
            sendPreAuth(20, randA, 21);
            byte[] open = sendPreAuth(16, randA, 18);
            if (open == null || open.length == 0) throw new BleError("The Tile did not open a channel.");
            int chPrefix = open[0] & 0xff;
            byte[] chData = Arrays.copyOfRange(open, 1, open.length);

            sessionKey = Arrays.copyOf(generateHmac(authKey, concat(randA, chData, new byte[]{(byte) chPrefix}, localToken)), 16);
            channelPrefix = chPrefix;

            byte[] ready = sendCid(18, new byte[]{19}, 1, 10000);
            parseReady(ready);
            Log.i(TAG, "link: " + shortAddress(address) + " features TSD=" + supported("TSD")
                    + " TDT=" + supported("TDT") + " TPFS=" + supported("TPFS")
                    + ", button settings in the key: " + (expectedTdt != null));
            if (supported("TFC")) {
                sendCid(15, new byte[]{1}, -1, 0);
            } else if (supported("TDG")) {
                sendCid(10, new byte[]{1}, -1, 0);
            } else {
                throw new BleError("This Tile's firmware cannot be used for ringing.");
            }

            long end = System.currentTimeMillis() + 25000;
            while (!tdgDone) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) throw new BleError("The Tile did not finish the handshake.");
                int[] f = frames.poll(left, TimeUnit.MILLISECONDS);
                if (f == null) continue;
                if (f[0] == -1) throw new BleError("The Tile disconnected.");
                unsolicited(f);
            }
            if (supported("PPM")) sendCid(6, new byte[0], -1, 0);
            if (supported("ADV_INT")) sendCid(7, new byte[]{2}, 9, 10000);
            if (supported("TCU")) {
                ByteBuffer tcu = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                tcu.putShort((short) 288).putShort((short) 304).putShort((short) 4).putShort((short) 600);
                sendCid(12, concat(new byte[]{3}, tcu.array()), 14, 15000);
            }
            if (supported("TDT") && expectedTdt != null) {
                sendCid(4, concat(new byte[]{1}, expectedTdt), -1, 0);
            }
            if (supported("TIME")) {
                long t = System.currentTimeMillis() / 1000 - 1451606400L;
                sendCid(13, concat(new byte[]{3}, longLe(t)), -1, 0);
            }
            if (supported("TPFS")) {
                try {
                    sendCid(5, new byte[]{6}, 7, 5000);
                } catch (Exception ignored) {
                    // the song map request is optional
                }
            }
            startHeartbeat();
        }

        /**
         * The tracker checks every ~30 s that the client is still there and closes the link when
         * the check goes unanswered (it looks like a plain remote disconnect). Answer it from one
         * small thread, so a kept link really stays open and the next Find starts at once.
         */
        private void startHeartbeat() {
            if (beatRunning) return;
            beatRunning = true;
            Thread t = new Thread(() -> {
                while (beatRunning && !disconnected) {
                    if (heartbeatDue.compareAndSet(true, false)) {
                        try {
                            sendCid(8, new byte[]{3}, -1, 0);
                            Log.i(TAG, "link: answered the tracker's heartbeat");
                        } catch (Exception e) {
                            Log.i(TAG, "link: heartbeat answer failed: " + e.getMessage());
                            break;
                        }
                    }
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                beatRunning = false;
            }, "tile-link-heartbeat");
            t.setDaemon(true);
            t.start();
        }

        private void parseReady(byte[] data) {
            byte[] nonce = data.length > 1 ? Arrays.copyOfRange(data, 1, data.length) : new byte[0];
            if (nonce.length >= 7) {
                byte[] info = Arrays.copyOf(nonce, 3);
                byte[] rest = Arrays.copyOfRange(nonce, 7, nonce.length);
                features = concat(info, rest);
            } else {
                features = nonce;
            }
        }

        private boolean supported(String name) {
            if (features == null) return false;
            int[] loc = FEATURES.get(name);
            if (loc == null) return false;
            int byteLoc = loc[0] > 2 ? loc[0] + 1 : loc[0];
            return byteLoc < features.length && (features[byteLoc] & (1 << loc[1])) != 0;
        }

        private static final Map<String, int[]> FEATURES = new HashMap<>();

        static {
            FEATURES.put("TDT", new int[]{0, 2});
            FEATURES.put("PPM", new int[]{0, 4});
            FEATURES.put("ADV_INT", new int[]{0, 5});
            FEATURES.put("TDG", new int[]{1, 2});
            FEATURES.put("TCU", new int[]{1, 4});
            FEATURES.put("TIME", new int[]{1, 5});
            FEATURES.put("TFC", new int[]{2, 0});
            FEATURES.put("TPFS", new int[]{2, 1});
            FEATURES.put("TSD", new int[]{3, 1});
        }
    }

    // ---------------------------------------------------------------- bytes

    static byte[] hmac(byte[] key, byte[] msg) throws Exception {
        byte[] padded = Arrays.copyOf(msg, 32);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(padded);
    }

    /** HMAC over the concatenation of the parts, zero-padded to 32 bytes. */
    static byte[] generateHmac(byte[] key, byte[] msg) throws Exception {
        return hmac(key, msg);
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }

    static byte[] longLe(long v) {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array();
    }

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static int[] payload(int[] frame) {
        return frame.length <= 2 ? new int[0] : Arrays.copyOfRange(frame, 2, frame.length);
    }

    private static byte[] toBytes(int[] a) {
        byte[] b = new byte[a.length];
        for (int i = 0; i < a.length; i++) b[i] = (byte) a[i];
        return b;
    }
}
