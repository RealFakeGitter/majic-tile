package com.buddyapps.majictile;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-effort automation for "find my tiles": read the Tile app's own saved sign-in through root,
 * then ask the Tile cloud for the account's trackers. When that is not possible the user can
 * import the same keys from the clipboard or a file; the result is identical.
 */
final class TileImport {

    private static final String TAG = "MajicTile";
    private static final String TILE_PKG = "com.thetileapp.tile";

    /** Where Android keeps an app's prefs, for the owner and for work/cloned users. */
    private static final String[] DATA_ROOTS = {
            "/data/user/0/", "/data/data/", "/data/user_de/0/",
            "/data/user/10/", "/data/user/11/",
    };

    static final class Result {
        List<Tiles.Tile> tiles;
        String problem = "";
    }

    private TileImport() {
    }

    static Result fromTileApp(Context ctx) {
        Result result = new Result();

        // 1. Does root work at all?
        Run who = su("id");
        Log.i(TAG, "su id: code=" + who.code + " out=" + oneLine(who.out) + " err=" + oneLine(who.err));
        if (!who.ok() || !who.out.contains("uid=0")) {
            result.problem = "Majic Tile has no root right now"
                    + (who.err.isEmpty() ? "" : " (" + oneLine(who.err) + ")")
                    + ". Grant it in Magisk, then scan again. Without root, copy the Tile app's "
                    + "export and use the clipboard.";
            return result;
        }

        // 2. Find the Tile app's prefs files: the location differs between versions and users.
        List<String> files = new ArrayList<>();
        for (String root : DATA_ROOTS) {
            String dir = root + TILE_PKG + "/shared_prefs";
            String listing = view("ls -a", dir);
            for (String name : listing.split("\n")) {
                name = name.trim();
                if (!name.endsWith(".xml")) continue;
                String path = dir + "/" + name;
                if (!files.contains(path)) {
                    if (name.equals("TilePrefs.xml")) files.add(0, path);
                    else files.add(path);
                }
            }
            if (!files.isEmpty()) break;
        }
        if (files.isEmpty()) {
            Run find = su("find /data/user /data/user_de /data/data -maxdepth 6 -path '*"
                    + TILE_PKG + "*' -name '*.xml' 2>&1 | head -20");
            if (find.out.isEmpty()) {
                find = su("nsenter --mount=/proc/1/ns/mnt -- find /data/user /data/user_de "
                        + "/data/data -maxdepth 6 -path '*" + TILE_PKG + "*' -name '*.xml' 2>&1 | head -20");
            }
            Log.i(TAG, "find xml: code=" + find.code + " -> " + oneLine(find.out));
            for (String path : find.out.split("\n")) {
                path = path.trim();
                if (path.startsWith("/") && path.endsWith(".xml") && !files.contains(path)) {
                    files.add(path);
                }
            }
        }

        // 3. Pull the sign-in out of whichever file has it.
        String cookie = "";
        String client = "";
        String from = "";
        StringBuilder tried = new StringBuilder();
        for (String path : files) {
            String xml = view("cat", path);
            Log.i(TAG, "cat " + path + ": length=" + xml.length());
            if (xml.startsWith("cat:") || xml.isEmpty()) continue;
            if (tried.length() > 0) tried.append(", ");
            tried.append(path.substring(path.lastIndexOf('/') + 1));
            String c = first(xml, "KEY_COOKIE", "key_cookie", "KEY_SESSION", "session_cookie");
            if (c.isEmpty()) c = valueLike(xml, "cookie");
            if (cookie.isEmpty() && !c.isEmpty()) {
                cookie = c;
                from = path;
                if (client.isEmpty()) client = clientUuid(xml);
                break;
            }
            if (client.isEmpty()) client = clientUuid(xml);
        }

        if (cookie.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (String path : files) {
                if (names.length() > 0) names.append(", ");
                names.append(path.substring(path.lastIndexOf('/') + 1));
            }
            Log.i(TAG, "no cookie; files: " + files);
            result.problem = "Root works, but I found no saved Tile sign-in"
                    + (names.length() == 0 ? " (no prefs files at all)." : " in " + names + ".")
                    + " Open the Tile app once while online, then scan again; without root, copy "
                    + "the Tile app's export and use the clipboard.";
            return result;
        }
        String clientFromPrefs = client;
        if (client.isEmpty()) client = UUID.randomUUID().toString();
        Log.i(TAG, "using sign-in from " + from + "; client="
                + (clientFromPrefs.isEmpty() ? "none, made one" : clientFromPrefs.substring(0, 8))
                + "; KEY_COOKIE=" + shape(from, "KEY_COOKIE")
                + "; KEY_CLIENT_UUID=" + shape(from, "KEY_CLIENT_UUID")
                + "; KEY_USER_UUID=" + shape(from, "KEY_USER_UUID"));

        // 4. Ask Tile's cloud for the account's tiles, with the app's own session.
        try {
            List<Tiles.Tile> out = new ArrayList<>();
            List<TileApi.Tile> foundTiles;
            try {
                foundTiles = TileApi.fetchTilesWithSession(cookie, client);
            } catch (IOException first) {
                Log.i(TAG, "cloud with session failed: " + oneLine(first.getMessage()));
                if (first.getMessage() != null && first.getMessage().contains("not allowed")) {
                    // Tile wants the client id registered before it answers for it
                    TileApi.registerClient(client);
                    foundTiles = TileApi.fetchTilesWithSession(cookie, client);
                } else {
                    throw first;
                }
            }
            for (TileApi.Tile found : foundTiles) {
                Tiles.Tile t = new Tiles.Tile();
                t.uuid = found.uuid.toLowerCase().replace(":", "").replace("-", "").trim();
                t.name = found.name == null || found.name.trim().isEmpty() ? "Tile" : found.name.trim();
                t.product = found.product == null ? "" : found.product;
                t.archetype = found.archetype == null ? "" : found.archetype;
                t.authKey = found.authKey == null ? "" : found.authKey.trim();
                t.tdt = found.tdtConfig == null ? "" : found.tdtConfig.trim();
                if (t.uuid.isEmpty() || t.authKey.isEmpty()) continue;
                out.add(t);
            }
            result.tiles = out;
            result.problem = out.isEmpty()
                    ? "The sign-in in " + from.substring(from.lastIndexOf('/') + 1)
                    + " returned no trackers with a BLE key. Open the Tile app once, then scan again."
                    : "";
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            result.problem = "The saved sign-in did not work: " + msg
                    + " Open the Tile app once so it refreshes its sign-in, then scan again.";
            localKeys(ctx);
        }
        return result;
    }

    /** Where the Tile app itself keeps keys, logged when the cloud refuses (for a fallback). */
    private static void localKeys(Context ctx) {
        String dir = "/proc/1/root/data/data/" + TILE_PKG;
        try {
            // A key Majic Tile already knows is a good needle: does the Tile app keep the same
            // text anywhere, so the scanner can read keys without the cloud?
            for (Tiles.Tile known : Tiles.load(ctx)) {
                if (known.authKey == null || known.authKey.isEmpty()) continue;
                Run byUuid = su("grep -ralF '" + known.uuid + "' " + dir + " 2>/dev/null | head -5");
                Run byKey = su("grep -ralF '" + known.authKey + "' " + dir + " 2>/dev/null | head -5");
                Run byName = su("grep -ralF '" + known.name.replace("'", "") + "' " + dir
                        + " 2>/dev/null | head -5");
                Log.i(TAG, "needle " + known.name + ": uuid->" + oneLine(byUuid.out)
                        + " | key->" + oneLine(byKey.out) + " | name->" + oneLine(byName.out));
            }
        } catch (Throwable e) {
            Log.i(TAG, "needle test failed: " + e);
        }
        for (String sub : new String[]{"/shared_prefs", "/databases", "/files", "/app_objects",
                "/no_backup"}) {
            Run ls = su("ls -la " + dir + sub + " 2>&1 | head -30");
            Log.i(TAG, "dir " + sub + ": " + oneLine(ls.out));
        }
        Run grep = su("grep -ral 'auth_key' " + dir + " 2>/dev/null | head -20");
        Log.i(TAG, "grep auth_key: " + oneLine(grep.out));
    }

    /** Type and size of a saved pref, without its secret value. */
    private static String shape(String path, String name) {
        String xml = view("cat", path);
        Matcher m = Pattern.compile("<(string|long|int|boolean|set) name=\"" + Pattern.quote(name)
                + "\">([^<]*)</\\1>").matcher(xml);
        if (!m.find()) return "missing";
        return m.group(1) + ":" + m.group(2).length();
    }

    /**
     * Runs a read through root, once in this app's own mount namespace and, if that fails, in
     * init's (the "normal" view of /data). Apps on Android 11+ get their own mount namespace,
     * and root started from inside the app inherits it, so a plain root shell can be blind to
     * other apps' data while /proc/1/root still shows it.
     */
    private static String view(String op, String path) {
        String viaInit = op + " /proc/1/root" + path + " 2>&1";
        Run init = su(viaInit);
        if (init.code == 0 && !init.out.isEmpty()) return init.out;

        Run here = su(op + " " + path + " 2>&1");
        if (here.code == 0 && !here.out.isEmpty()) {
            Log.i(TAG, "direct view worked: " + oneLine(op + " " + path));
            return here.out;
        }

        String viaNs = "nsenter --mount=/proc/1/ns/mnt -- " + op + " " + path + " 2>&1";
        Run ns = su(viaNs);
        if (ns.code == 0 && !ns.out.isEmpty()) {
            Log.i(TAG, "via nsenter: " + oneLine(viaNs) + " -> " + oneLine(ns.out));
            return ns.out;
        }

        Log.i(TAG, "view failed: " + oneLine(op + " " + path) + " | here=" + oneLine(here.out)
                + " | init=" + oneLine(init.out) + " | ns=" + oneLine(ns.out));
        return here.out;
    }

    // ------------------------------------------------------------ reading the Tile app

    private static final class Run {
        int code = -1;
        String out = "";
        String err = "";

        boolean ok() {
            return code == 0;
        }
    }

    /** Runs a command through su; returns what it wrote and its exit code. */
    private static Run su(String command) {
        final Run run = new Run();
        final Process[] proc = new Process[1];
        final StringBuilder out = new StringBuilder();
        final StringBuilder err = new StringBuilder();
        Thread worker = new Thread(() -> {
            try {
                Process p = new ProcessBuilder("su", "-c", command).start();
                proc[0] = p;
                Thread o = drain(p.getInputStream(), out);
                Thread e = drain(p.getErrorStream(), err);
                p.waitFor();
                o.join(2000);
                e.join(2000);
                run.code = p.exitValue();
            } catch (Throwable ignored) {
                // no su binary, or it refused: code stays -1
            }
        }, "tile-su");
        worker.setDaemon(true);
        worker.start();
        try {
            worker.join(20000);
        } catch (InterruptedException ignored) {
        }
        if (worker.isAlive()) {
            if (proc[0] != null) proc[0].destroy();
            worker.interrupt();
        }
        run.out = out.toString().trim();
        run.err = err.toString().trim();
        return run;
    }

    private static Thread drain(InputStream in, StringBuilder into) {
        Thread t = new Thread(() -> {
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (into) {
                        into.append(line).append('\n');
                    }
                }
                r.close();
            } catch (Throwable ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static String first(String xml, String... names) {
        for (String name : names) {
            String v = string(xml, name);
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    private static String string(String xml, String name) {
        Matcher m = Pattern.compile("<string name=\"" + Pattern.quote(name) + "\">([^<]*)</string>")
                .matcher(xml);
        return m.find() ? unescape(m.group(1)).trim() : "";
    }

    /** Any string whose key mentions [word], e.g. a cookie saved under a version-specific name. */
    private static String valueLike(String xml, String word) {
        Matcher m = Pattern.compile("<string name=\"([^\"]*" + Pattern.quote(word) + "[^\"]*)\">([^<]*)</string>",
                Pattern.CASE_INSENSITIVE).matcher(xml);
        while (m.find()) {
            String v = unescape(m.group(2)).trim();
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    private static String unescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
    }

    /** The app's client id, kept next to its cookie; a fresh one when it cannot be found. */
    private static String clientUuid(String xml) {
        Matcher m = Pattern.compile(
                "<string name=\"([^\"]*client[^\"]*)\">([0-9a-fA-F-]{36})</string>",
                Pattern.CASE_INSENSITIVE).matcher(xml);
        while (m.find()) return m.group(2);
        return "";
    }

    private static String oneLine(String s) {
        String one = s.replace('\n', ' ').trim();
        return one.length() > 200 ? one.substring(0, 200) + "\u2026" : one;
    }
}
