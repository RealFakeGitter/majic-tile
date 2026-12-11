package com.buddyapps.majictile;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

/** The runtime permissions a Bluetooth scan needs, which differ by Android version. */
final class Perms {

    private Perms() {
    }

    /**
     * True when this app may scan for trackers. Before Android 12 a scan needs location; from 12 on
     * it needs Nearby devices, and both parts of it, since talking to the adapter needs Bluetooth
     * connect.
     */
    static boolean canScan(Context ctx) {
        if (Build.VERSION.SDK_INT >= 31) {
            return has(ctx, Manifest.permission.BLUETOOTH_SCAN)
                    && has(ctx, Manifest.permission.BLUETOOTH_CONNECT);
        }
        return has(ctx, Manifest.permission.ACCESS_FINE_LOCATION);
    }

    static boolean has(Context ctx, String permission) {
        return ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }
}
