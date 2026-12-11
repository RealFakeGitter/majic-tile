# Adding a Tile to Majic Tile

## Why it isn't just pairing

A Tile is paired in the Tile app, but every command over Bluetooth (ring, find) is signed with a
secret key, the `auth_key`, that is unique to that tracker. Only Tile's servers know it; the Tile
app downloads it after you activate the tile while signed in. Majic Tile cannot ask for it, so it
needs that key once per tile.

## Steps

1. Activate the new tile in the Tile app (or the Life360 app) on your phone, as usual, while the
   phone is online. That is what makes Tile's server create the tile's key.

2. In Majic Tile, at the bottom of the home screen, tap **Add tiles**. You get four ways to bring
   keys in, and Majic Tile only shows the trackers you do not have yet:

   - **Scan the Tile app** — reads the Tile app's own saved sign-in on the phone and asks Tile's
     cloud which tiles the account has. It needs root for Majic Tile: grant it once in the Magisk
     prompt. It lists only trackers that are not in Majic Tile yet and skips the "phone" entries
     (phones with the Tile app, not trackers).
   - **Use the clipboard** — the quick one: copy a key block (or a whole export) anywhere, tap
     this, and the new trackers appear ticked.
   - **Choose a key file** — pick a `.json`/`.txt` export with a file picker.
   - **Paste a key by hand** — type a single block for one tile.

3. Tick the trackers you want and tap **Add N tiles**. Tiles already in Majic Tile are listed as
   skipped; there is nothing to undo if you leave them ticked.

4. Open the tile and tap **Ring** to check it works. If it says "No <name> nearby", the scan timed
   out (move closer, check Bluetooth) or the key belongs to another tile.

5. Optional: on the tile's page, tap **Left-behind alert** to have the app watch it in the
   background and alert you five minutes after it goes out of range.

## What a key block looks like

```json
{"uuid": "1a2b3c4d5e6f7788",
 "name": "Keys",
 "authKey": "U87ZV6MlMrEYBHdcxwZ5Eg=="}
```

- `uuid` is the tile's 16-character id.
- `authKey` is its Base64 secret key (12 bytes).
- The Tile cloud export spelling also works: `tile_uuid`, `auth_key` and
  `expected_tdt_cmd_config`, and a whole `{"tiles": [ ... ]}` block can be pasted too.

## Notes

- A key copied from the cloud stays valid; it does not expire with the account session.
- Keys are secret. Don't post them anywhere or send them to anyone. Majic Tile keeps them on the
  phone only (`assets/tiles.json` for preloaded keys, or the app's own settings after adding).
- **Remove this tile** on a tile's page deletes its key from the app.
