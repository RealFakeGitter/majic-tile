package com.buddyapps.majictile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Minimal Tile cloud client.
 *
 * Only used once, at sign-in, to download each tracker's auth_key (plus name, battery and the
 * firmware TDT parameter). Presence and ringing afterwards are done locally over BLE.
 * The password is never stored.
 *
 * Tile is part of Life360 now and the app got a Life360 login layer, so this imitates the
 * Android app's identity and reports the server's own message when it refuses.
 */
final class TileApi {

    private static final String API = "https://production.tile-api.com/api/v1";
    private static final String APP_ID = "android-tile-production";
    private static final String APP_VERSION = "2.149.0";
    private static final String USER_AGENT = "Tile/6832 (Android 16; Pixel 8)";

    static final class Tile {
        String uuid = "";
        String name = "";
        String product = "";
        String archetype = "";
        String authKey = "";
        String tdtConfig = "";
        String batteryStatus = "";

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("uuid", uuid);
                o.put("name", name);
                o.put("product", product);
                o.put("archetype", archetype);
                o.put("authKey", authKey);
                o.put("tdt", tdtConfig);
                o.put("battery", batteryStatus);
            } catch (Exception ignored) {
            }
            return o;
        }

        static Tile fromJson(JSONObject o) {
            Tile t = new Tile();
            t.uuid = o.optString("uuid", "");
            t.name = o.optString("name", "");
            t.product = o.optString("product", "");
            t.archetype = o.optString("archetype", "");
            t.authKey = o.optString("authKey", "");
            t.tdtConfig = o.optString("tdt", "");
            t.batteryStatus = o.optString("battery", "");
            return t;
        }

        String batteryText() {
            if ("NONE".equals(batteryStatus)) return "battery ok";
            if ("LEVEL2".equals(batteryStatus)) return "battery low";
            if ("LEVEL1".equals(batteryStatus)) return "battery dead";
            return "battery unknown";
        }
    }

    private TileApi() {
    }

    /** Sign in and return the account's trackers that have an auth key. */
    static List<Tile> fetchTiles(String email, String password) throws IOException {
        String clientUuid = UUID.randomUUID().toString();

        request("PUT", "clients/" + clientUuid, clientUuid,
                form("app_id", APP_ID, "app_version", APP_VERSION, "locale", "en-US"));
        request("POST", "clients/" + clientUuid + "/sessions", clientUuid,
                form("email", email, "password", password));

        List<Tile> out = new ArrayList<>();
        JSONArray states = resultArray(request("GET", "tiles/tile_states", clientUuid, null));
        readTiles(states, clientUuid, null, out);
        if (out.isEmpty()) {
            throw new IOException("Signed in, but no trackers with a BLE key were found.");
        }
        return out;
    }

    /**
     * The same list, but with the Tile app's own saved session instead of a password: the account
     * is still signed in on this phone even though the login screen now belongs to Life360.
     */
    static List<Tile> fetchTilesWithSession(String cookie, String clientUuid) throws IOException {
        if (clientUuid == null || clientUuid.isEmpty()) clientUuid = UUID.randomUUID().toString();
        List<Tile> out = new ArrayList<>();
        JSONArray states = resultArray(request("GET", "tiles/tile_states", clientUuid, null, cookie));
        readTiles(states, clientUuid, cookie, out);
        if (out.isEmpty()) {
            throw new IOException("The Tile app's saved sign-in did not return any trackers. "
                    + "Open the Tile app once, then try again.");
        }
        return out;
    }

    private static void readTiles(JSONArray states, String clientUuid, String cookie, List<Tile> out) {
        for (int i = 0; i < states.length(); i++) {
            JSONObject st = states.optJSONObject(i);
            if (st == null) continue;
            String tileId = st.optString("tile_id", "");
            if (tileId.isEmpty()) continue;
            try {
                JSONObject raw = resultObject(request("GET", "tiles/" + tileId, clientUuid, null, cookie));
                String authKey = raw.optString("auth_key", "");
                if (authKey.isEmpty()) continue; // e.g. Tile Labels have no BLE key
                Tile t = new Tile();
                t.uuid = raw.optString("tile_uuid", tileId);
                t.name = raw.optString("name", "Tile");
                t.product = raw.optString("product", "");
                t.archetype = raw.optString("archetype", "");
                t.authKey = authKey;
                t.batteryStatus = raw.optString("battery_status", "");
                JSONObject fw = raw.optJSONObject("firmware");
                if (fw != null) t.tdtConfig = fw.optString("expected_tdt_cmd_config", "");
                out.add(t);
            } catch (IOException perTile) {
                // one odd tile must not stop the list
            }
        }
    }

    private static String form(String... kv) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (sb.length() > 0) sb.append('&');
            try {
                sb.append(URLEncoder.encode(kv[i], "UTF-8")).append('=')
                        .append(URLEncoder.encode(kv[i + 1] == null ? "" : kv[i + 1], "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return sb.toString();
    }

    /** Introduces a client id to Tile, the step the app does before its first request. */
    static void registerClient(String clientUuid) throws IOException {
        request("PUT", "clients/" + clientUuid, clientUuid,
                form("app_id", APP_ID, "app_version", APP_VERSION, "locale", "en-US"));
    }

    private static String request(String method, String path, String clientUuid, String body)
            throws IOException {
        return request(method, path, clientUuid, body, null);
    }

    private static String request(String method, String path, String clientUuid, String body,
                                  String cookie) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(API + "/" + path).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", USER_AGENT);
            c.setRequestProperty("tile_api_version", "1.0");
            c.setRequestProperty("tile_app_id", APP_ID);
            c.setRequestProperty("tile_app_version", APP_VERSION);
            c.setRequestProperty("tile_client_uuid", clientUuid);
            c.setRequestProperty("Accept", "application/json");
            if (cookie != null && !cookie.isEmpty()) {
                c.setRequestProperty("Cookie", cookie.contains("=") ? cookie : "KEY_COOKIE=" + cookie);
            }
            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                c.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = c.getOutputStream();
                os.write(bytes);
                os.close();
            }
            int code = c.getResponseCode();
            if (code >= 400) {
                String bodyText = "";
                try {
                    InputStream err = c.getErrorStream();
                    if (err != null) bodyText = readAll(err);
                } catch (Exception ignored) {
                }
                String server = serverMessage(bodyText);
                if (server.isEmpty()) server = "HTTP " + code + " from Tile";
                if (code == 401 || code == 403) {
                    throw new IOException("Tile refused the sign-in: " + server);
                }
                throw new IOException("Tile error: " + server);
            }
            return readAll(c.getInputStream());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String serverMessage(String json) {
        try {
            JSONObject o = new JSONObject(json);
            JSONObject result = o.optJSONObject("result");
            if (result != null) {
                String m = result.optString("message", "");
                if (!m.isEmpty()) return m;
                String e = result.optString("error", "");
                if (!e.isEmpty()) return e;
            }
            String m = o.optString("message", "");
            if (!m.isEmpty()) return m;
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String readAll(InputStream in) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line);
        r.close();
        return sb.toString();
    }

    private static JSONObject resultObject(String json) throws IOException {
        try {
            return new JSONObject(json).optJSONObject("result");
        } catch (Exception e) {
            throw new IOException("Unexpected answer from Tile.");
        }
    }

    private static JSONArray resultArray(String json) throws IOException {
        try {
            JSONArray a = new JSONObject(json).optJSONArray("result");
            return a == null ? new JSONArray() : a;
        } catch (Exception e) {
            throw new IOException("Unexpected answer from Tile.");
        }
    }
}
