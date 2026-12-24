# Majic Tile

An open-source Tile-compatible tracker app for Android, built to work **without the Tile app
and without Tile's cloud**.

Majic Tile talks to Tile trackers over Bluetooth LE: it rings them, shows how close they are,
remembers where they were seen, and alerts you when you leave one behind. Pressing a tracker's
own button rings your phone — loudly, even on silent — with the Tile app archived or uninstalled.

## What it does

- **Ring a tracker** from your phone, or keep it ringing until you tap "Found it" or press
  the tracker's button, which also silences the tracker at once.
- **Find** shows the live signal strength while you walk around.
- **Ring the phone** from any Tile's button press (detected from its Bluetooth advertisement).
  The Tile sounds for a second to confirm that the phone is ringing.
- **Left-behind alert** for the trackers you choose, five minutes after one goes out of range.
- **Local location history** per tracker, on the phone only, with a map and "Open in Maps".
- **Add tiles later** from a key block, a key file, the clipboard, or from the Tile app's own
  account on a rooted phone.

Everything runs on the phone. There is no Majic Tile server and no analytics.

## What you need

Each Tile is signed with a secret BLE key (`authKey`) that only Tile's servers know. Majic Tile
cannot ask Tile for it, so you bring the key in once per tracker. See
[docs/ADD-A-TILE.md](docs/ADD-A-TILE.md).

A key stays valid after it is imported; it does not expire with your Tile account session.
**Keys are secrets — never post them or send them to anyone.**

## Android notes

- Android 12+: needs the "Nearby devices" permission to scan and connect.
- Android 14+: the full-screen "Found it" screen needs the *full-screen notifications* app op:
  `cmd appops set --uid com.buddyapps.majictile USE_FULL_SCREEN_INTENT allow`
  (the app offers a button for this).
- Hardened ROMs that mute non-foreground audio (for example CalyxOS AudioHardening) also need,
  once per install:
  `cmd appops set com.buddyapps.majictile PLAY_AUDIO allow` and the same for
  `TAKE_AUDIO_FOCUS`, `CONTROL_AUDIO`, `CONTROL_AUDIO_PARTIAL` and `AUDIO_ALARM_VOLUME`.
- The background watch uses foreground services: `connectedDevice` for Bluetooth, plus
  `location` so sightings can be saved with a place.

## Building

Majic Tile has no Gradle setup; it is built with the Android SDK build tools directly:

```
./build-apk.sh .
```

Requirements: `javac`, `aapt2`, `d8`, `apksigner`, `python3`, and `android.jar` (Android 36).
Set `SDK_JAR` or `ANDROID_HOME`; the first build creates a signing key in `build/`.
The output is the signed `build/app.apk`.

The launcher icon can be redrawn with `python3 make-icon.py`.

## Layout

```
AndroidManifest.xml      permissions, activities, foreground services
java/…/MainActivity      tile list, ring/find, settings
java/…/TileBle           scans, GATT link, TOA handshake, ring, signal
java/…/ButtonWatchService  always-on advert scan: button press, button-based sightings
java/…/GuardService      left-behind watch (presence, verify, alert)
java/…/Places, History   location fixes and the local sighting history
java/…/TileImport, TileApi  adding tiles (key blocks, key files, Tile app account)
java/…/AddTilesActivity, MapActivity, HistoryActivity, RingActivity  screens
assets/tiles.json        no tiles in this build; tiles are added in the app
```

## Disclaimer

This is an independent project. It is **not affiliated with, endorsed by, or supported by
Tile, Inc. or Life360**. "Tile" is their trademark. Use at your own risk: a tracker's key is a
secret, and this app only touches your own trackers, on your own phone.
