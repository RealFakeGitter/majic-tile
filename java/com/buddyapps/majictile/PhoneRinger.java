package com.buddyapps.majictile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;

/**
 * "Find my phone": a loud alarm-stream ring that is not silenced by silent or vibrate mode.
 * The alarm stream keeps working in silent mode, and we push it to its maximum.
 */
final class PhoneRinger {

    private static final String FILE = "findphone.wav";
    private static final String CHANNEL = "phone_ring";
    private static final int NOTIFICATION_ID = 30;

    /** One ringer for the whole app, so the activity, the tile button and the watcher share it. */
    private static PhoneRinger shared;
    static volatile boolean ringing;

    private final Context ctx;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaPlayer player;
    private Vibrator vibrator;

    /** The tracker whose button started this ring, so Found it can silence it too. */
    private volatile String ringTileUuid;
    private volatile String ringTileName;

    private PhoneRinger(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    static synchronized PhoneRinger get(Context ctx) {
        if (shared == null) shared = new PhoneRinger(ctx);
        return shared;
    }

    boolean isRinging() {
        return player != null;
    }

    void start() {
        start(0);
    }

    /** Start the ring from a Tile's button press: Found it also stops the Tile's own beep. */
    void startFromTile(String uuid, String name, long maxMs) {
        if (player != null) return;
        ringTileUuid = uuid;
        ringTileName = name;
        start(maxMs);
    }

    /** Start the ring; with [maxMs] > 0 it stops by itself after that time. */
    void start(long maxMs) {
        if (player != null) return;
        if (maxMs > 0) {
            handler.postDelayed(() -> stop(), maxMs);
        }
        try {
            File f = new File(ctx.getCacheDir(), FILE);
            if (!f.exists() || f.length() < 1000) writeWav(f);

            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
            am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0);

            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            String sound = ctx.getSharedPreferences("magictile", Context.MODE_PRIVATE)
                    .getString("ring_uri", null);
            if (sound != null && !sound.isEmpty()) {
                mp.setDataSource(ctx, Uri.parse(sound));
            } else {
                mp.setDataSource(f.getAbsolutePath());
            }
            mp.setLooping(true);
            mp.prepare();
            mp.start();
            player = mp;
            ringing = true;

            startVibration();
            showNotification();
        } catch (Exception e) {
            stop();
        }
    }

    void stop() {
        if (player != null) {
            try {
                player.stop();
            } catch (Exception ignored) {
            }
            player.release();
            player = null;
        }
        ringing = false;
        stopVibration();
        cancelNotification();
        String uuid = ringTileUuid;
        String name = ringTileName;
        ringTileUuid = null;
        ringTileName = null;
        if (uuid != null && !uuid.isEmpty()) {
            // the button that rang the phone also made the Tile itself beep: quiet it now
            new Thread(() -> TileBle.stopButtonBeep(ctx, uuid, name), "tile-quiet").start();
        }
    }

    /** A heads-up "Found it" card, so the ring can be stopped without opening the app. */
    private void showNotification() {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Phone ringing",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Shown while Majic Tile rings this phone.");
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            Intent open = new Intent(ctx, RingActivity.class);
            PendingIntent full = PendingIntent.getActivity(ctx, 2, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Intent stopIt = new Intent(ctx, RingActivity.class).putExtra("stop", true);
            PendingIntent stopPi = PendingIntent.getActivity(ctx, 3, stopIt,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(ctx, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle("Your phone is ringing")
                    .setContentText("Tap Found it to stop")
                    .setContentIntent(full)
                    .setFullScreenIntent(full, true)
                    .addAction(new Notification.Action.Builder(null, "Found it", stopPi).build())
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setPriority(Notification.PRIORITY_MAX)
                    .build();
            nm.notify(NOTIFICATION_ID, n);
        } catch (Throwable e) {
            android.util.Log.w("MajicTile", "ring notification failed: " + e.getMessage());
        }
    }

    private void cancelNotification() {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIFICATION_ID);
        } catch (Throwable ignored) {
        }
    }

    private void startVibration() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vibrator = vm == null ? null : vm.getDefaultVibrator();
            } else {
                vibrator = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator == null || !vibrator.hasVibrator()) return;
            long[] pattern = {0, 400, 200, 400, 800};
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
            } else {
                vibrator.vibrate(pattern, 0);
            }
        } catch (Exception ignored) {
        }
    }

    private void stopVibration() {
        try {
            if (vibrator != null) vibrator.cancel();
        } catch (Exception ignored) {
        }
        vibrator = null;
    }

    /** A short two-tone alarm pattern, 16-bit mono 44.1 kHz, looped by the player. */
    private static void writeWav(File f) throws Exception {
        final int rate = 44100;
        final double[] pattern = {0.25, 0.12, 0.25, 0.38}; // seconds: beep, pause, beep, pause
        final double[] freqs = {880, 0, 1180, 0};
        int total = 0;
        for (double d : pattern) total += (int) (d * rate);

        byte[] pcm = new byte[total * 2];
        int pos = 0;
        for (int s = 0; s < pattern.length; s++) {
            int n = (int) (pattern[s] * rate);
            for (int i = 0; i < n; i++, pos += 2) {
                double amp = 0;
                if (freqs[s] > 0) {
                    double env = Math.min(1.0, Math.min(i / (0.01 * rate), (n - i) / (0.01 * rate)));
                    amp = Math.sin(2 * Math.PI * freqs[s] * i / rate) * 0.85 * env;
                }
                short v = (short) (amp * Short.MAX_VALUE);
                pcm[pos] = (byte) (v & 0xFF);
                pcm[pos + 1] = (byte) ((v >> 8) & 0xFF);
            }
        }

        FileOutputStream out = new FileOutputStream(f);
        int dataLen = pcm.length;
        int riffLen = 36 + dataLen;
        byte[] header = new byte[44];
        put(header, 0, "RIFF");
        le32(header, 4, riffLen);
        put(header, 8, "WAVEfmt ");
        le32(header, 16, 16);
        le16(header, 20, 1);
        le16(header, 22, 1);
        le32(header, 24, rate);
        le32(header, 28, rate * 2);
        le16(header, 32, 2);
        le16(header, 34, 16);
        put(header, 36, "data");
        le32(header, 40, dataLen);
        out.write(header);
        out.write(pcm);
        out.close();
    }

    private static void put(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) b[off + i] = (byte) s.charAt(i);
    }

    private static void le32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void le16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }
}
