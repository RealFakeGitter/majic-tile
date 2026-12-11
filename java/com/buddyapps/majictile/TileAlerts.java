package com.buddyapps.majictile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;

import java.util.Locale;

/**
 * Watches the Tile app's notifications. When a Tile's button is pressed, the Tile app posts its
 * "find my phone" alert; this rings the phone on the alarm stream (loud, even on silent).
 */
public class TileAlerts extends NotificationListenerService {

    static final String TILE_PKG = "com.thetileapp.tile";
    private static final String TAG = "MajicTile";

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || !TILE_PKG.equals(sbn.getPackageName())) return;
        Notification n = sbn.getNotification();
        String text = describe(n);
        if (!isFindMyPhone(n, text)) {
            maybeBattery(this, n, text);
            Log.i(TAG, "Tile notification ignored: " + text);
            return;
        }
        Log.i(TAG, "Tile button pressed: " + text);
        PhoneRinger.get(this).start(5 * 60_000L);
    }

    /**
     * A Tile tracker reports its battery only through Tile's cloud, which the app can't reach any
     * more. The Tile app itself posts "battery low" alerts, so repeat those as a Majic Tile alert:
     * they show even when the Tile app's own notifications are silenced, and stay in the list.
     */
    private void maybeBattery(Context ctx, Notification n, String text) {
        String t = text.toLowerCase(Locale.US);
        if (!t.contains("battery")) return;
        if (!(t.contains("low") || t.contains("replace") || t.contains("dead"))) return;
        String body = text;
        try {
            Bundle e = n.extras;
            if (e != null) {
                String title = str(e.getCharSequence(Notification.EXTRA_TITLE));
                String more = str(e.getCharSequence(Notification.EXTRA_TEXT));
                if (!title.isEmpty()) body = title + (more.isEmpty() || more.equals(title) ? "" : " \u2014 " + more);
            }
        } catch (Throwable ignored) {
        }
        android.content.SharedPreferences p = ctx.getSharedPreferences("magictile", Context.MODE_PRIVATE);
        String key = "battery_" + body.hashCode();
        long last = p.getLong(key, 0L);
        if (System.currentTimeMillis() - last < 12L * 3600_000L) return;
        p.edit().putLong(key, System.currentTimeMillis()).apply();

        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("battery", "Tile battery low",
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Repeats the Tile app's low-battery alerts.");
            nm.createNotificationChannel(ch);
        }
        Notification out = new Notification.Builder(ctx, "battery")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Tile battery low")
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setPriority(Notification.PRIORITY_HIGH)
                .build();
        nm.notify(40, out);
        Log.i(TAG, "battery alert: " + body);
    }

    /** The same rules the previous companion app used successfully. */
    private static boolean isFindMyPhone(Notification n, String text) {
        String t = text.toLowerCase(Locale.US);
        if (t.contains("ringing your phone") || t.contains("find my phone")
                || t.contains("find phone") || t.contains("ring my phone")) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= 26 && n.getChannelId() != null) {
            String ch = n.getChannelId().toLowerCase(Locale.US);
            if (ch.contains("fmp")) return true; // Tile's "find my phone" channel
        }
        // Deliberately nothing broader: a low-battery or status alert must not ring the phone.
        return false;
    }

    private static String describe(Notification n) {
        StringBuilder sb = new StringBuilder();
        try {
            if (Build.VERSION.SDK_INT >= 26 && n.getChannelId() != null) {
                sb.append('[').append(n.getChannelId()).append("] ");
            }
            Bundle e = n.extras;
            if (e != null) {
                String title = str(e.getCharSequence(Notification.EXTRA_TITLE));
                String body = str(e.getCharSequence(Notification.EXTRA_TEXT));
                if (!title.isEmpty()) sb.append(title);
                if (!body.isEmpty() && !body.equals(title)) sb.append(" | ").append(body);
            }
            if (n.category != null) sb.append(" {").append(n.category).append('}');
        } catch (Throwable t) {
            sb.append("unreadable");
        }
        return sb.toString();
    }

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    // ---------------------------------------------------------------- state

    static boolean isEnabled(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(ctx.getContentResolver(),
                    "enabled_notification_listeners");
            if (TextUtils.isEmpty(enabled)) return false;
            return enabled.contains(ctx.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    static ComponentName component(Context ctx) {
        return new ComponentName(ctx, TileAlerts.class);
    }
}
