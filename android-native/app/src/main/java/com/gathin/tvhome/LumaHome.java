package com.gathin.tvhome;

import android.app.AlertDialog;
import android.app.role.RoleManager;
import android.os.Build;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.function.Consumer;

import static com.gathin.tvhome.LumaRoomControls.controlService;
import static com.gathin.tvhome.LumaRoomControls.entityLabel;
import static com.gathin.tvhome.LumaSocket.json;
import static com.gathin.tvhome.LumaSocket.put;

/** Supplies Home Assistant tiles and readings to the native launcher. */
final class LumaHome {
    static final String REMOTE = "dev.lumax.remote.";
    private static final String[] SENSOR_KEYS = {"temperature", "humidity", "co2"};
    private static final String[] SENSOR_CLASSES = {"temperature", "humidity", "carbon_dioxide"};
    private static final String[] SENSOR_NAMES = {"Temperature", "Humidity", "Carbon dioxide"};
    private static final int[] SENSOR_ICONS = {R.drawable.ic_lumax_temperature, R.drawable.ic_lumax_humidity, R.drawable.ic_lumax_co2};
    private static final long REFRESH_MS = 20000;
    private final MainActivity activity;
    private final Runnable tilesChanged;
    private final LumaSocket socket = new LumaSocket();
    private final Handler main = new Handler(android.os.Looper.getMainLooper());
    private final Runnable refresh = this::refresh;
    private final LumaPreferences credentials;
    private final SharedPreferences cache;
    final LumaTileArt artwork;
    final LumaPictureSearch pictureSearch;
    private final LumaMedia media;
    private final LumaRoomControls roomControls;
    private final LinearLayout readings;
    private final TextView[] values = new TextView[SENSOR_KEYS.length];
    private JSONObject preferences;
    private JSONObject config;
    private final SharedSettings shared;
    private JSONObject lgIcons;
    private String cachedConfig;
    private String iconVersion, iconTv, iconRequest = "";
    private JSONArray devices = new JSONArray();
    private List<AppAdapter.Entry> tiles = new ArrayList<>();
    private String tileSignature;
    private boolean overlayRequested;
    private boolean configSubscribed;
    private boolean active;
    private String status = "Home Assistant disconnected";

    LumaHome(MainActivity activity, Runnable tilesChanged) {
        this.activity = activity;
        this.tilesChanged = tilesChanged;
        credentials = new LumaPreferences(activity.getSharedPreferences("lumax", 0));
        cache = activity.getSharedPreferences("luma-native", 0);
        artwork = new LumaTileArt(activity, cache, this::reloadArtwork);
        pictureSearch = new LumaPictureSearch(activity, artwork);
        media = new LumaMedia(activity);
        update = new LumaUpdate(activity);
        roomControls = new LumaRoomControls(activity, socket, false, state -> media.showCamera(
                preferences.optString("url"), preferences.optString("token"),
                json("camera", state.optString("entity_id"), "title", entityLabel(state))));
        media.observeRoomControls(roomControls);
        preferences = parse(credentials.get());
        shared = SharedSettings.get(activity);
        // LumaX before 0.5.5 kept the Streamer-only room here; the shared settings take it over once.
        for (String kind : SENSOR_KEYS) if (!preferences.optString("sensor_" + kind).isEmpty()) shared.seed(kind, preferences.optString("sensor_" + kind));
        if (preferences.optJSONArray("controls") != null) shared.seed("controls", preferences.optJSONArray("controls"));
        shared.listen(() -> {
            applyAppearance();
            if (shared.has("hidden_apps")) applyTvHidden();
            if (!active) return;
            buildTiles(true);
            flushShared();
            if (socket.isReady()) refresh();
        });
        cachedConfig = cache.getString("catalog", "{}");
        config = parse(cachedConfig);
        lgIcons = parse(cache.getString("lg-icons", "{}"));
        iconVersion = cache.getString("lg-icons-version", "");
        iconTv = cache.getString("lg-icons-tv", "");
        readings = activity.findViewById(R.id.lumaClimate);
        for (int i = 0; i < values.length; i++) {
            TextView reading = new TextView(activity);
            reading.setTextColor(0xffe6e7ee);
            reading.setTextSize(14);
            reading.setCompoundDrawablePadding(dp(5));
            reading.setCompoundDrawablesRelativeWithIntrinsicBounds(SENSOR_ICONS[i], 0, 0, 0);
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-2, -2);
            layout.setMarginEnd(dp(14));
            readings.addView(reading, layout);
            values[i] = reading;
        }
        renderReadings(new JSONArray());
        buildTiles(false);
        applyAppearance();
    }

    List<AppAdapter.Entry> tiles() { return tiles; }

    private static final long FOLLOW_INTERVAL_MS = 30_000;
    private final LumaUpdate update;
    private long lastFollow = -FOLLOW_INTERVAL_MS;

    void resume() {
        active = true;
        if (directLinked()) LgCatalog.get(activity).refresh(false, () -> { tileSignature = null; buildTiles(true); });
        update.checkDaily(release -> {
            if (!active) return;
            if (release != null) message("LumaX " + release.version + " is available in Settings → System.");
            else if (tvUpdate() != null) message("Luma Home " + tvUpdate() + " is out for the TV: Settings → System.");
        });
        HomeKeyService.applyLumaHomeShortcut();
        if (!preferences.optString("token").isEmpty()) connect();
    }

    void pause() {
        active = false;
        main.removeCallbacksAndMessages(null);
        socket.close();
        media.close();
        media.closeNotification();
        roomControls.close();
    }

    private void connect() {
        iconRequest = "";
        overlayRequested = false;
        configSubscribed = false;
        String address = preferences.optString("url"), token = preferences.optString("token");
        socket.open(address, token, () -> {
            status = "Home Assistant connected";
            socket.request("luma_home/list", json(), result -> {
                devices = array(result);
                if (preferences.optString("tv").isEmpty() && devices.length() == 1) {
                    JSONObject tv = devices.optJSONObject(0);
                    if (tv != null) update("tv", tv.optString("tv_id"));
                }
                subscribeConfig();
                refresh();
            });
            learnHomeAssistantId();
        }, reason -> {
            status = reason;
            if (active && reason.equals("Home Assistant is offline.")) {
                followHomeAssistant();
                main.postDelayed(this::connect, 5000);
            }
        });
    }

    /** Remember which Home Assistant this is, so a new IP can be followed later. */
    private void learnHomeAssistantId() {
        if (!preferences.optString("ha_uuid").isEmpty()) return;
        String url = preferences.optString("url");
        new LumaDiscovery(activity, hosts -> {
            String uuid = LumaDiscovery.uuidAt(hosts, url);
            if (active && !uuid.isEmpty() && url.equals(preferences.optString("url"))) update("ha_uuid", uuid);
        }).start();
    }

    /**
     * Home Assistant stopped answering: look for the same installation on the
     * network and keep the token if it only changed address.
     */
    private void followHomeAssistant() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastFollow < FOLLOW_INTERVAL_MS) return;
        lastFollow = now;
        String uuid = preferences.optString("ha_uuid"), url = preferences.optString("url");
        if (uuid.isEmpty()) return;
        new LumaDiscovery(activity, hosts -> {
            String moved = LumaDiscovery.movedAddress(hosts, uuid, url);
            if (!active || moved == null || !url.equals(preferences.optString("url"))) return;
            if (update("url", moved)) {
                status = "Home Assistant moved to " + moved;
                main.removeCallbacksAndMessages(null);
                connect();
            }
        }).start();
    }

    private void refresh() {
        main.removeCallbacks(refresh);
        if (!active || !socket.isReady()) return;
        String tv = preferences.optString("tv");
        if (tv.isEmpty() || "standalone".equals(tv)) {
            boolean configured = false;
            for (String key : SENSOR_KEYS) configured |= !sensor(key).isEmpty();
            if (configured) socket.request("get_states", json(), result -> renderReadings(array(result)));
        } else if (configSubscribed) {
            fetchArtwork(tv);
            refreshPairedReadings(tv);
        }
        else socket.request("luma_home/config/get", json("tv_id", tv), result -> receiveConfig(tv, result));
        main.postDelayed(refresh, REFRESH_MS);
    }

    private void subscribeConfig() {
        String tv = preferences.optString("tv");
        if (tv.isEmpty() || "standalone".equals(tv)) return;
        socket.subscribe("luma_home/config/subscribe", json("tv_id", tv), ignored -> { }, snapshot -> {
            if (!tv.equals(preferences.optString("tv"))) return;
            configSubscribed = true;
            receiveConfig(tv, snapshot);
        });
    }

    private void receiveConfig(String tv, Object snapshot) {
        if (!active || !(snapshot instanceof JSONObject) || !tv.equals(preferences.optString("tv"))) return;
        JSONObject updated = (JSONObject) snapshot;
        if (!tv.equals(updated.optString("tv_id"))) return;
        JSONArray catalog = array(updated.opt("catalog"));
        if (catalog.length() == 0 && !updated.optBoolean("catalog_ready")
                && !updated.optBoolean("streamer_only") && tv.equals(config.optString("tv_id"))) {
            catalog = array(config.opt("catalog"));
            put(updated, "catalog", catalog);
        }
        config = updated;
        JSONObject news = shared.fromHomeAssistant(updated.optJSONObject("settings"));
        if (news.length() > 0) {
            JSONObject stamps = json();
            for (java.util.Iterator<String> it = news.keys(); it.hasNext(); ) { String key = it.next(); put(stamps, key, shared.time(key)); }
            LumaLink.get(activity).sendShared(news, stamps);
        }
        flushShared();
        applyAppearance();
        String saved = json("tv_id", tv, "entry_id", config.optString("entry_id"), "streamer_only", config.optBoolean("streamer_only"),
                "catalog", catalog, "settings", sharedSettings()).toString();
        if (!saved.equals(cachedConfig)) {
            cachedConfig = saved;
            cache.edit().putString("catalog", saved).apply();
        }
        buildTiles(true);
        fetchArtwork(tv);
        subscribeOverlays(tv);
        refreshPairedReadings(tv);
    }

    private void refreshPairedReadings(String tv) {
        JSONArray ids = new JSONArray();
        for (String key : SENSOR_KEYS) if (!sensor(key).isEmpty()) ids.put(sensor(key));
        if (ids.length() == 0) renderReadings(new JSONArray());
        else socket.request("luma_home/states", json("tv_id", tv, "entity_ids", ids), result -> {
            if (tv.equals(preferences.optString("tv"))) renderReadings(array(result));
        });
    }

    /** The room's settings: Home Assistant's copy of the Luma Home room, under the shared ones kept here. */
    /** dev.lumax.remote.app.X → X, dev.lumax.remote.inputN → com.webos.app.hdmiN: the TV's own app ids. */
    static String tvAppId(String pkg) {
        if (pkg == null || !pkg.startsWith(REMOTE)) return null;
        String key = pkg.substring(REMOTE.length()).replaceFirst("/.*$", "");
        if (key.startsWith("app.")) return key.substring(4);
        if (key.matches("input[1-4]")) return "com.webos.app.hdmi" + key.substring(5);
        return null;
    }

    static String tvTilePackage(String id) {
        java.util.regex.Matcher input = java.util.regex.Pattern.compile("com\\.webos\\.app\\.hdmi([1-4])").matcher(id);
        if (input.matches()) return REMOTE + "input" + input.group(1);
        return id.matches("[A-Za-z0-9._-]+") ? REMOTE + "app." + id : null;
    }

    /** LumaX leads: the first four TV tiles in its order become the TV's dock (shared pins). */
    void tvOrderChanged(List<String> keys) {
        JSONArray pins = new JSONArray();
        for (String key : keys) {
            String id = tvAppId(key);
            if (id != null && pins.length() < 4) pins.put(id);
        }
        if (pins.length() > 0) shared.set(activity, "pins", pins);
    }

    /** The TV or Home Assistant changed which TV apps are hidden: hide the same tiles here. */
    private void applyTvHidden() {
        JSONArray wanted = array(shared.values().opt("hidden_apps"));
        java.util.Set<String> want = new java.util.HashSet<>();
        for (int i = 0; i < wanted.length(); i++) {
            String pkg = tvTilePackage(wanted.optString(i));
            if (pkg != null) want.add(pkg);
        }
        java.util.Set<String> removed = LibraryApps.loadRemoved(activity);
        boolean changed = false;
        LibraryApps.applyingShared = true;
        try {
            for (String pkg : want) if (!removed.contains(pkg)) changed |= LibraryApps.save(activity, pkg, false);
            for (String pkg : removed) if (pkg.startsWith(REMOTE) && tvAppId(pkg) != null && !want.contains(pkg))
                changed |= LibraryApps.save(activity, pkg, true);
        } finally { LibraryApps.applyingShared = false; }
        if (changed) tilesChanged.run();
    }

    /** The shared settings as this Streamer has them (Home Assistant's, with newer changes on top). */
    JSONObject roomSettings() { return sharedSettings(); }

    private JSONObject sharedSettings() {
        JSONObject room = config.optJSONObject("settings");
        JSONObject merged = room == null ? json() : parse(room.toString());
        JSONObject own = shared.values();
        for (java.util.Iterator<String> it = own.keys(); it.hasNext(); ) { String key = it.next(); put(merged, key, own.opt(key)); }
        return merged;
    }

    /** Sends Home Assistant what changed here or on the TV while it could not hear about it. */
    private void flushShared() {
        if (!paired() || !socket.isReady()) return;
        JSONObject patch = shared.pendingPatch();
        if (patch.length() == 0) return;
        List<String> keys = new ArrayList<>();
        for (java.util.Iterator<String> it = patch.keys(); it.hasNext(); ) keys.add(it.next());
        String tv = preferences.optString("tv");
        socket.request("luma_home/config/set", json("tv_id", tv, "settings", patch), result -> {
            if (result == null) return;
            shared.stored(keys);
            receiveConfig(tv, result);
        });
    }

    private String sensor(String kind) {
        return sharedSettings().optString(kind);
    }

    private boolean paired() {
        return !config.optString("tv_id").isEmpty() && config.optString("tv_id").equals(preferences.optString("tv"));
    }

    private int streamerPort() {
        if (directLinked()) return LumaLink.get(activity).input();
        JSONObject shared = sharedSettings();
        return shared.optBoolean("lumax_enabled") ? shared.optInt("lumax_input", 1) : preferences.optInt("input", 1);
    }

    private void subscribeOverlays(String tv) {
        if (overlayRequested) return;
        overlayRequested = true;
        String[] renderer = {""};
        socket.subscribe("luma_home/lumax/subscribe", json("tv_id", tv, "streamer_input", streamerPort()), result -> {
            if (result instanceof JSONObject) renderer[0] = ((JSONObject) result).optString("renderer");
        }, event -> {
            if (!active || !paired() || !tv.equals(config.optString("tv_id")) || renderer[0].isEmpty()) return;
            String kind = event.optString("kind");
            if ("dismiss".equals(kind)) {
                if (!media.hasOverlay() && !roomControls.isShowing()) return;
            } else {
                if (!activity.hasWindowFocus() && !media.hasCamera() && !media.hasForwardedVoice()) return;
                if ("camera".equals(kind)) {
                    if (!LumaMedia.validCamera(event)) return;
                } else if ("announcement".equals(kind)) {
                    if (!LumaAnnouncement.valid(event)) return;
                } else if (!"quick".equals(kind) && !"notification".equals(kind) && !"voice".equals(kind)) return;
            }
            socket.request("luma_home/lumax/ack", json("tv_id", tv, "renderer", renderer[0], "nonce", event.optString("nonce")), result -> {
                if (!active || !(result instanceof JSONObject) || !((JSONObject) result).optBoolean("accepted")) return;
                switch (kind) {
                    case "quick": showControls(); break;
                    case "notification": media.showNotification(event); break;
                    case "announcement": media.showAnnouncement(socket, preferences.optString("url"), event); break;
                    case "voice": media.showForwardedVoice(preferences.optString("url"), event); break;
                    case "camera": media.showCamera(preferences.optString("url"), preferences.optString("token"), event); break;
                    case "dismiss": media.close(); roomControls.close(); break;
                }
            });
        });
    }

    private void fetchArtwork(String tv) {
        String version = config.optString("artwork_version");
        if (version.isEmpty() || (tv.equals(iconTv) && version.equals(iconVersion)) || !iconRequest.isEmpty()) return;
        iconRequest = version;
        socket.request("luma_home/catalog/artwork", json("tv_id", tv), result -> {
            iconRequest = "";
            if (!(result instanceof JSONObject) || !tv.equals(preferences.optString("tv"))) return;
            JSONObject response = (JSONObject) result;
            String latestVersion = config.optString("artwork_version");
            String receivedVersion = response.optString("version");
            JSONObject icons = response.optJSONObject("icons");
            if (!latestVersion.equals(receivedVersion) || icons == null) {
                if (!latestVersion.equals(version)) fetchArtwork(tv);
                return;
            }
            lgIcons = icons;
            iconVersion = receivedVersion;
            iconTv = tv;
            cache.edit().putString("lg-icons", lgIcons.toString()).putString("lg-icons-version", iconVersion)
                    .putString("lg-icons-tv", iconTv).apply();
            reloadArtwork();
        });
    }

    private void renderReadings(JSONArray states) {
        boolean shown = false;
        for (int i = 0; i < values.length; i++) {
            TextView target = values[i];
            String value = reading(states, sensor(SENSOR_KEYS[i]), i == 0 ? 1 : 0);
            target.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
            if (!value.isEmpty()) {
                target.setText(value);
                target.setContentDescription(SENSOR_NAMES[i] + " " + value);
                shown = true;
            }
        }
        readings.setVisibility(shown && sharedSettings().optBoolean("climate", true) ? View.VISIBLE : View.GONE);
    }

    private static String reading(JSONArray states, String entity, int decimals) {
        if (entity.isEmpty()) return "";
        for (int i = 0; i < states.length(); i++) {
            JSONObject state = states.optJSONObject(i);
            if (state == null || !state.optString("entity_id").equals(entity)) continue;
            double number = state.optDouble("state");
            if (!Double.isFinite(number)) return "";
            NumberFormat format = NumberFormat.getNumberInstance();
            format.setMaximumFractionDigits(decimals);
            JSONObject attributes = state.optJSONObject("attributes");
            String unit = attributes == null ? "" : attributes.optString("unit_of_measurement");
            return format.format(number) + ("%".equals(unit) || unit.isEmpty() ? unit : " " + unit);
        }
        return "";
    }

    private void buildTiles(boolean notify) {
        boolean haTv = paired() && !config.optBoolean("streamer_only");
        boolean tvKnown = haTv || directLinked();
        SoundbarDirect bar = SoundbarDirect.get(activity);
        List<String[]> soundbarTiles = tvKnown ? bar.tiles() : new ArrayList<>();
        if (!tvKnown) {
            if (!tiles.isEmpty()) { tiles = new ArrayList<>(); if (notify) tilesChanged.run(); }
            tileSignature = null;
            return;
        }
        JSONObject shared = sharedSettings();
        // Linked: the TV's own app list (no Home Assistant). Otherwise the room's catalog from Home Assistant.
        boolean directApps = directLinked() && LgCatalog.get(activity).apps().length() > 0;
        JSONArray catalog = directApps ? LgCatalog.get(activity).apps() : haTv ? array(config.opt("catalog")) : new JSONArray();
        JSONObject directIcons = directApps ? LgCatalog.get(activity).icons() : null;
        int port = streamerPort();
        int other = port == 2 ? 1 : 2;
        String inputLabel = shared.optString("hdmi" + other, "HDMI " + other);
        StringBuilder soundbarSignature = new StringBuilder(bar.tvInput() + ":");
        for (String[] t : soundbarTiles) soundbarSignature.append(t[0]).append('=').append(t[1]).append(';');
        String signature = catalog + "|" + (directIcons == null ? "" : directIcons.length()) + "|" + other + "|" + inputLabel + "|" + config.optString("tv_id") + "|" + soundbarSignature;
        if (signature.equals(tileSignature)) return;
        tileSignature = signature;
        ArrayList<AppAdapter.Entry> next = new ArrayList<>();
        // A soundbar on that TV input gets a tile per device plugged into it, instead of one plain HDMI tile.
        for (String[] t : soundbarTiles) next.add(soundbarTile(t[0], t[1]));
        if (soundbarTiles.isEmpty() || bar.tvInput() != other) next.add(tile("input" + other, inputLabel, "input", other, null));
        for (int i = 0; i < catalog.length(); i++) {
            JSONObject app = catalog.optJSONObject(i);
            if (app == null) continue;
            String id = app.optString("id");
            if (!app.optBoolean("visible", true) || !id.matches("[A-Za-z0-9._-]+") || id.startsWith("com.webos.app.hdmi")) continue;
            String icon = directIcons != null ? directIcons.optString(id, null)
                    : iconTv.equals(config.optString("tv_id")) ? lgIcons.optString(id) : null;
            next.add(tile("app." + id, app.optString("title", id), id, 0, icon));
        }
        tiles = next;
        if (notify) tilesChanged.run();
    }

    private AppAdapter.Entry tile(String key, String title, String app, int port, String icon) {
        String pkg = REMOTE + key;
        String label = Cards.cleanLabel(artwork.title(pkg, title), title);
        Drawable art = artwork.picture(pkg, icon);
        Drawable fallback = activity.getDrawable(port != 0 ? R.drawable.ic_input : R.drawable.ic_lumax_tv);
        return new AppAdapter.Entry(AppAdapter.Entry.REMOTE, label, new ComponentName(pkg, "Tile"), art,
                art == null ? fallback : null, null, 0, () -> launch(app, port));
    }

    /** A device behind the soundbar: the TV goes to the soundbar's input, the soundbar to the device's input,
     *  both directly (no Home Assistant). */
    private AppAdapter.Entry soundbarTile(String source, String name) {
        String pkg = REMOTE + "soundbar." + source;
        String label = Cards.cleanLabel(artwork.title(pkg, name), name);
        Drawable art = artwork.picture(pkg, null);
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        int icon = lower.contains("switch") ? R.drawable.ic_lumax_switch2 : lower.contains("steam") ? R.drawable.ic_lumax_steam : R.drawable.ic_input;
        return new AppAdapter.Entry(AppAdapter.Entry.REMOTE, label, new ComponentName(pkg, "Tile"), art,
                art == null ? activity.getDrawable(icon) : null, null, 0, () -> openSoundbarInput(source, name));
    }

    private void openSoundbarInput(String source, String name) {
        SoundbarDirect bar = SoundbarDirect.get(activity);
        LgDirect.get(activity).switchInput(bar.tvInput(), (ok, error) -> {
            if (!ok) message(error == null ? "The TV did not switch input." : error);
        });
        bar.select(source, (ok, error) -> { if (!ok) message(name + ": " + error); });
    }

    /** Opens an LG tile. The TV is asked directly first, so HDMI and LG apps work without Home Assistant;
     *  Home Assistant is the fallback when the TV can't be reached or hasn't been allowed yet. */
    private void launch(String app, int port) {
        LgDirect lg = LgDirect.get(activity);
        if (!lg.enabled()) { launchViaHomeAssistant(app, port, null); return; }
        // Linked: everything stays between the devices; only an unlinked setup falls back to Home Assistant.
        LgDirect.Done done = (ok, error) -> {
            if (ok) return;
            if (directLinked()) message(error == null ? "The TV did not answer." : error);
            else launchViaHomeAssistant(app, port, error);
        };
        if (port != 0) lg.switchInput(port, done);
        else lg.launchApp(app, done);
    }

    private void launchViaHomeAssistant(String app, int port, String directError) {
        if (!socket.isReady()) { message(directError != null ? directError : "Home Assistant is offline."); return; }
        JSONObject service = json("entry_id", config.optString("entry_id"));
        if (port != 0) put(service, "input", port);
        else put(service, "app", app);
        socket.request("call_service", json("domain", "luma_home", "service", port == 0 ? "launch_app" : "select_input",
                "service_data", service), result -> { if (result == null) message("The LG could not open this tile."); });
    }

    /** Artwork changed (any tile, Android apps included): rebuild the LG tiles and refresh the grid. */
    private void reloadArtwork() { tileSignature = null; buildTiles(false); tilesChanged.run(); }

    private void showSidePanel(AlertDialog.Builder builder) { showSidePanel(builder.create()); }

    private void showSidePanel(AlertDialog dialog) {
        Window window = dialog.getWindow();
        if (window != null) LumaPanel.sideSheet(activity, window);
        dialog.show();
        if (window != null) LumaPanel.sideSheet(activity, window);
        if (dialog.getListView() != null) dialog.getListView().setSelector(R.drawable.luma_panel_focus);
    }

    private static final String DOT = " · ";

    /** One settings row: what it says and what it does. Rows are built per visit, so hidden rows can never
     *  shift another row's action. */
    private static final class Row {
        final int icon; final String name, state; final Runnable action;
        Row(int icon, String name, String state, Runnable action) {
            this.icon = icon; this.name = name; this.state = state; this.action = action;
        }
        /** "Name · state": the state goes on the right, like Room controls. */
        Row(String label, Runnable action) {
            int dot = label.indexOf(DOT);
            boolean split = dot > 0 && label.indexOf(':') < 0;
            this.icon = 0;
            this.name = split ? label.substring(0, dot) : label;
            this.state = split ? label.substring(dot + DOT.length()) : null;
            this.action = action;
        }
    }

    /** Every LumaX settings list: title with Done (top level) or Back, then rows. Back on the remote
     *  goes up one level, like the Back pill. */
    private void showRows(String title, List<Row> rows, Runnable back) {
        android.content.Context theme = new android.view.ContextThemeWrapper(activity, R.style.Theme_LumaPanel);
        AlertDialog[] shown = new AlertDialog[1];
        LinearLayout header = LumaPanel.panelHeader(theme, title, back == null ? "Done" : "Back", () -> {
            if (shown[0] != null) shown[0].dismiss();
            if (back != null) back.run();
        });
        boolean icons = false;
        for (Row row : rows) icons |= row.icon != 0;
        final boolean withIcons = icons;
        android.widget.ArrayAdapter<Row> adapter = new android.widget.ArrayAdapter<Row>(theme, 0, rows) {
            @Override public View getView(int position, View converted, android.view.ViewGroup parent) {
                Row row = getItem(position);
                return LumaPanel.RowView.of(converted, theme).set(withIcons ? row.icon : 0, row.name, row.state, false, -1);
            }
        };
        AlertDialog.Builder builder = LumaPanel.dialog(activity).setCustomTitle(header)
                .setAdapter(adapter, (dialog, which) -> rows.get(which).action.run());
        if (back != null) builder.setOnCancelListener(dialog -> back.run());
        shown[0] = builder.create();
        showSidePanel(shown[0]);
        LumaPanel.styleList(activity, shown[0].getListView());
    }

    private static String onOff(boolean on) { return on ? "On" : "Off"; }

    /** Same sections, names and order as Settings in Luma Home on the TV. */
    void showSettings() {
        LumaLink link = LumaLink.get(activity);
        JSONObject room = sharedSettings();
        List<Row> rows = new ArrayList<>();
        int toDo = 0;
        for (SetupStep step : setupSteps()) if (step.needed && !step.done) toDo++;
        rows.add(new Row(R.drawable.ic_lumax_setup, "Setup", toDo == 0 ? "All done" : toDo + " to do", this::showSetup));
        int hidden = LibraryApps.loadRemoved(activity).size();
        rows.add(new Row(R.drawable.ic_lumax_grid, "Apps", hidden == 0 ? null : hidden + " hidden", this::showApps));
        int controls = controlIds().length();
        rows.add(new Row(R.drawable.ic_lumax_light, "Room controls", preferences.optString("url").isEmpty() ? "Needs Home Assistant"
                : controls == 0 ? "None" : controls + (controls == 1 ? " control" : " controls"), this::showRoomSettings));
        rows.add(new Row(R.drawable.ic_lumax_image, "Appearance", room.optString("background").trim().isEmpty()
                ? room.optString("theme", "Twilight") : "Own picture", this::showAppearance));
        rows.add(new Row(R.drawable.ic_lumax_mic, "Remote and assistant",
                "tap".equals(room.optString("voice_mode")) ? "Tap to speak" : "Hold to speak", this::showRemoteSettings));
        rows.add(new Row(R.drawable.ic_lumax_screen, "LG TV", lgStatus(link), this::showLgSettings));
        rows.add(new Row(R.drawable.ic_lumax_house, "Home Assistant", socket.isReady() ? (paired() ? config.optString("name", "Connected") : "Connected")
                : preferences.optString("url").isEmpty() ? "Not set up" : "Offline", this::showHomeAssistantSettings));
        SoundbarDirect bar = SoundbarDirect.get(activity);
        rows.add(new Row(R.drawable.ic_lumax_soundbar, "Soundbar", bar.configured() ? bar.name() : "Not set up", this::showSoundbarSettings));
        boolean updates = update.available() != null || (link.linked() && !link.tvAppVersion().isEmpty() && tvUpdate() != null);
        rows.add(new Row(R.drawable.ic_lumax_gear, "System", updates ? "Update available" : null, this::showSystem));
        showRows("Settings", rows, null);
    }

    private void showApps() {
        List<Row> rows = new ArrayList<>();
        int hidden = LibraryApps.loadRemoved(activity).size();
        rows.add(new Row(0, activity.getString(R.string.lumax_hidden_apps), hidden == 0 ? "None" : String.valueOf(hidden), this::showHiddenApps));
        rows.add(new Row(0, activity.getString(R.string.reorder), null, activity::startReorder));
        showRows("Apps", rows, this::showSettings);
    }

    private void showRoomSettings() {
        JSONObject room = sharedSettings();
        List<Row> rows = new ArrayList<>();
        rows.add(new Row(0, "Room name", room.optString("room", "Home"), () -> edit("Room name", room.optString("room", "Home"), false, value -> {
            if (!value.trim().isEmpty()) saveLgSetting("room", value.trim(), this::showRoomSettings);
        })));
        for (int i = 0; i < SENSOR_KEYS.length; i++) {
            int index = i;
            String entity = room.optString(SENSOR_KEYS[i]);
            rows.add(new Row(0, SENSOR_NAMES[i], entity.isEmpty() ? "None" : entity.replaceFirst("^sensor\\.", ""), () -> chooseSensor(index)));
        }
        int controls = controlIds().length();
        rows.add(new Row(0, "Controls", controls == 0 ? "None" : String.valueOf(controls), this::configureControls));
        showRows("Room controls", rows, this::showSettings);
    }

    private void showAppearance() {
        JSONObject room = sharedSettings();
        int idle = room.optInt("idle", 0);
        boolean climate = room.optBoolean("climate", true);
        List<Row> rows = new ArrayList<>();
        rows.add(new Row(0, "Backdrop", room.optString("theme", "Twilight"), () -> showSidePanel(LumaPanel.dialog(activity)
                .setTitle("Backdrop").setItems(LumaBackdrop.THEMES, (d, which) -> saveLgSetting("theme", LumaBackdrop.THEMES[which], this::showAppearance))
                .setNegativeButton("Back", (d, b) -> showAppearance()))));
        rows.add(new Row(0, "Picture URL", room.optString("background").isEmpty() ? "None" : "Set", () ->
                edit("Picture URL", room.optString("background"), false, value -> saveLgSetting("background", value.trim(), this::showAppearance))));
        rows.add(new Row(0, "Idle clock", idle == 0 ? "Off" : idle + " min", () -> {
            int[] delays = {0, 1, 2, 5, 10, 15, 30};
            String[] labels = {"Off", "1 minute", "2 minutes", "5 minutes", "10 minutes", "15 minutes", "30 minutes"};
            showSidePanel(LumaPanel.dialog(activity).setTitle("Idle clock")
                    .setItems(labels, (d, which) -> saveLgSetting("idle", delays[which], this::showAppearance))
                    .setNegativeButton("Back", (d, b) -> showAppearance()));
        }));
        String night = room.optString("night_clock", "off");
        String[] nightModes = {"off", "late", "bed"}, nightLabels = {"Shows the time", "LA:TE", "Go to bed"};
        int nightIndex = Math.max(0, java.util.Arrays.asList(nightModes).indexOf(night));
        rows.add(new Row(0, "Night clock", nightLabels[nightIndex], () -> showSidePanel(LumaPanel.dialog(activity).setTitle("Night clock")
                .setItems(nightLabels, (d, which) -> saveLgSetting("night_clock", nightModes[which], this::showAppearance))
                .setNegativeButton("Back", (d, b) -> showAppearance()))));
        if (nightIndex > 0) {
            String[] halves = new String[48];
            for (int i = 0; i < 48; i++) halves[i] = String.format(java.util.Locale.ROOT, "%02d:%02d", i / 2, i % 2 * 30);
            for (String[] part : new String[][]{{"night_from", "Night clock from", "00:00"}, {"night_to", "Night clock until", "06:00"}}) {
                rows.add(new Row(0, part[1], room.optString(part[0], part[2]), () -> showSidePanel(LumaPanel.dialog(activity).setTitle(part[1])
                        .setItems(halves, (d, which) -> saveLgSetting(part[0], halves[which], this::showAppearance))
                        .setNegativeButton("Back", (d, b) -> showAppearance()))));
            }
        }
        rows.add(new Row(0, "Room widgets", climate ? "Shown" : "Hidden", () -> saveLgSetting("climate", !climate, this::showAppearance)));
        showRows("Appearance", rows, this::showSettings);
    }

    private void showSystem() {
        LumaLink link = LumaLink.get(activity);
        List<Row> rows = new ArrayList<>();
        rows.add(new Row(0, "Default home app", null, () -> openAndroidDefaults(Settings.ACTION_HOME_SETTINGS)));
        LumaUpdate.Release pending = update.available();
        rows.add(new Row(0, "Software update", pending == null ? "Check now" : "Install " + pending.version, this::softwareUpdate));
        if (link.linked() && !link.tvAppVersion().isEmpty()) {
            String tv = tvUpdate();
            rows.add(new Row(0, "TV app", tv == null ? "Up to date" : "Luma Home " + tv + " available", this::tvAppUpdate));
        }
        showRows("System", rows, this::showSettings);
    }

    /** Settings shown alike on the TV and here, and the shared look applied to this home screen. */
    private LumaBackdrop backdrop;

    void applyAppearance() {
        JSONObject room = sharedSettings();
        if (backdrop == null) backdrop = new LumaBackdrop(activity, activity.findViewById(R.id.root));
        backdrop.apply(room.optString("theme", "Twilight"), room.optString("background"), preferences.optString("url"));
        if (room.has("idle")) activity.setIdleClockMinutes(room.optInt("idle"));
    }

    private static final class SetupStep {
        final String label; final boolean done, needed; final Runnable action;
        SetupStep(String label, boolean done, boolean needed, Runnable action) {
            this.label = label; this.done = done; this.needed = needed; this.action = action;
        }
    }

    /** What a working LumaX needs, in the order to do it, then the optional extras. */
    private List<SetupStep> setupSteps() {
        LumaLink link = LumaLink.get(activity);
        boolean linked = directLinked();
        List<SetupStep> steps = new ArrayList<>();
        steps.add(new SetupStep("Remote helper", HomeKeyService.isRunning(), true, () -> {
            Intent settings = SystemSettings.intent(activity, Settings.ACTION_ACCESSIBILITY_SETTINGS);
            if (settings == null) { message("Turn on LumaX in Android's Accessibility settings."); return; }
            message("Turn on LumaX's Home key helper.");
            activity.startActivity(settings);
        }));
        steps.add(new SetupStep("Link with the LG TV", linked, true, this::showLgSettings));
        steps.add(new SetupStep("Luma Home on the TV", linked && link.tvHasLuma(), true, () -> {
            if (!linked) { message("Link with the LG TV first."); return; }
            LumaPanel.dialog(activity).setTitle("Luma Home on the TV")
                    .setMessage("Install Luma Home from the TV's Homebrew Channel. It switches inputs instantly and "
                            + "lets the TV's remote open LumaX.")
                    .setPositiveButton("Open on the TV", (dialog, button) -> LgDirect.get(activity).launchApp(
                            "org.webosbrew.hbchannel", (ok, error) -> { if (!ok) message("The TV did not answer."); }))
                    .setNegativeButton("Later", null).show();
        }));
        steps.add(new SetupStep("TV app update", !linked || link.tvAppVersion().isEmpty() || tvUpdate() == null,
                true, this::tvAppUpdate));
        steps.add(new SetupStep("LumaX update", update.available() == null, true, this::softwareUpdate));
        steps.add(new SetupStep("Soundbar", SoundbarDirect.get(activity).configured(), false, this::showSoundbarSettings));
        steps.add(new SetupStep("Home Assistant", paired(), false, this::showHomeAssistantSettings));
        return steps;
    }

    private void showSetup() {
        List<Row> rows = new ArrayList<>();
        for (SetupStep step : setupSteps())
            rows.add(new Row(0, step.label, step.done ? "Done" : step.needed ? "To do" : "Optional", step.action));
        showRows("Setup", rows, this::showSettings);
    }

    /** A newer Luma Home for the TV than the one it last reported, or null. */
    private String tvUpdate() {
        LumaLink link = LumaLink.get(activity);
        return link.linked() ? update.tvUpdate(link.tvAppVersion()) : null;
    }

    private void tvAppUpdate() {
        String tv = tvUpdate();
        if (tv == null) { message("The TV has the newest Luma Home."); return; }
        LumaPanel.dialog(activity).setTitle("Luma Home " + tv + " for the TV")
                .setMessage("The TV installs it from the Homebrew Channel: open it, choose Luma Home, then Update.")
                .setPositiveButton("Open on the TV", (dialog, button) -> LgDirect.get(activity).launchApp(
                        "org.webosbrew.hbchannel", (ok, error) -> { if (!ok) message("The TV did not answer."); }))
                .setNegativeButton("Later", null).show();
    }

    private String lgStatus(LumaLink link) {
        LgDirect lg = LgDirect.get(activity);
        if (link.linked() && lg.paired()) return "Linked (HDMI " + link.input() + ")";
        if (paired() && !config.optBoolean("streamer_only")) return "Through Home Assistant";
        return "Not linked";
    }

    /** Settings the TV applies (Luma Home runtime): straight to the TV when linked, else through Home Assistant. */
    private boolean directLinked() { return LumaLink.get(activity).linked() && LgDirect.get(activity).paired(); }

    private boolean tvSettingsAvailable() { return directLinked() || (paired() && !config.optBoolean("streamer_only")); }

    private void showLgSettings() {
        LumaLink link = LumaLink.get(activity);
        boolean linked = directLinked();
        boolean lgNavigation = cache.getBoolean(LumaRemoteOverlay.LG_REMOTE_NAVIGATION, false);
        JSONObject room = sharedSettings();
        List<Row> rows = new ArrayList<>();
        if (!linked) rows.add(new Row("Link with the LG TV", this::linkTv));
        else rows.add(new Row(0, link.tvName(), "HDMI " + link.input() + (link.tvHasLuma() ? "" : " · No Luma Home"), this::explainLink));
        if (linked || tvSettingsAvailable()) {
            rows.add(new Row(0, "Google remote in LG apps", onOff(lgNavigation), () -> {
                cache.edit().putBoolean(LumaRemoteOverlay.LG_REMOTE_NAVIGATION, !lgNavigation).apply();
                showLgSettings();
            }));
            boolean hook = room.optBoolean("home_button");
            rows.add(new Row(0, "LG Home button shortcut", onOff(hook), () -> saveLgSetting("home_button", !hook, this::showLgSettings)));
            boolean cycle = room.optBoolean("input_button_cycle");
            rows.add(new Row(0, "LG Input button", cycle ? "Switch HDMI 1 / 2" : "LG input picker", () -> saveLgSetting("input_button_cycle", !cycle, this::showLgSettings)));
            boolean mic = room.optBoolean("microphone");
            rows.add(new Row(0, "LG remote microphone", onOff(mic), () -> saveLgSetting("microphone", !mic, this::showLgSettings)));
            boolean noSignal = room.optBoolean("no_signal");
            rows.add(new Row(0, "Home when HDMI has no signal", onOff(noSignal), () -> saveLgSetting("no_signal", !noSignal, this::showLgSettings)));
            boolean screensaver = room.optBoolean("screensaver");
            rows.add(new Row(0, "Clock as LG screensaver", onOff(screensaver), () -> saveLgSetting("screensaver", !screensaver, this::showLgSettings)));
        }
        if (linked) {
            rows.add(new Row("Link again (after moving HDMI port)", this::linkTv));
            rows.add(new Row("Unlink the LG TV", this::unlinkTv));
        }
        showRows("LG TV", rows, this::showSettings);
    }

    private void explainLink() {
        LumaLink link = LumaLink.get(activity);
        String text = "LumaX and the TV talk directly, without Home Assistant.\n\n"
                + "Home opens LumaX; hold Home for Room controls. The LG remote does the same once Luma Home's Home shortcut is on "
                + "(Luma Home → Settings → System & voice).\n\n"
                + (link.tvHasLuma() ? "" : "Install Luma Home on the TV (Homebrew Channel) to use the LG remote.\n\n")
                + cecAdvice();
        LumaPanel.dialog(activity).setTitle("LG TV link").setMessage(text.trim())
                .setPositiveButton("OK", (d, b) -> showLgSettings()).show();
    }

    /** Google TV puts the Streamer to sleep when the TV changes input; then the first Google remote press wakes it
     *  and asks the TV to switch back before LumaX can run. Explain it when that setting is on. */
    private String cecAdvice() {
        int off = Settings.Global.getInt(activity.getContentResolver(), "hdmi_control_auto_device_off_enabled", -1);
        if (off == 1) return "Tip: to use the Google remote on other inputs, turn off \"Turn off device when TV is switched to another input\" "
                + "in Settings → System → Power & energy.";
        return "";
    }

    private void linkTv() {
        message("Linking… If the TV asks to allow LumaX, accept it with the LG remote.");
        LumaLink.get(activity).link((ok, error) -> {
            if (!active) return;
            HomeKeyService.applyLink();
            if (ok) {
                message("Linked with the LG TV.");
                LgCatalog.get(activity).refresh(true, () -> { tileSignature = null; buildTiles(true); });
                if (!cache.getBoolean(LumaRemoteOverlay.ENABLED, false))
                    message("Turn on Home button shortcuts under Remote and assistant to use Home over other inputs.");
                buildTiles(true);
            } else {
                LumaPanel.dialog(activity).setTitle("Could not link").setMessage(error == null ? "The TV did not answer." : error)
                        .setPositiveButton("OK", null).show();
            }
            showLgSettings();
        });
    }

    private void unlinkTv() {
        LumaPanel.dialog(activity).setTitle("Unlink the LG TV?")
                .setMessage("LumaX and the TV will work on their own again. You can link them again any time.")
                .setPositiveButton("Unlink", (d, b) -> LumaLink.get(activity).unlink((ok, error) -> {
                    HomeKeyService.applyLink();
                    LgCatalog.get(activity).forget();
                    message(ok ? "Unlinked." : "Unlinked here; the TV could not be reached, so unlink it there too.");
                    if (active) { buildTiles(true); showLgSettings(); }
                }))
                .setNegativeButton("Cancel", (d, b) -> showLgSettings()).show();
    }

    private void showHomeAssistantSettings() {
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("Find Home Assistant", this::findHomeAssistant));
        rows.add(new Row("Address · " + (preferences.optString("url").isEmpty() ? "Not set" : preferences.optString("url")), () -> {
            if (preferences.optString("url").isEmpty()) findHomeAssistant();
            else editAddress();
        }));
        rows.add(new Row("Access token" + (preferences.optString("token").isEmpty() ? " · Not set" : " · Set"), () ->
                edit("Access token", "", true, value -> {
                    if (preferences.optString("url").isEmpty()) { message("Set the Home Assistant address first."); return; }
                    if (!value.isEmpty() && update("token", value)) connect();
                })));
        rows.add(new Row("Luma Home room · " + (paired() ? config.optString("name", "Chosen") : "Not chosen"), this::chooseTv));
        if (!directLinked()) {
            rows.add(new Row("Streamer HDMI port · HDMI " + streamerPort(), () -> LumaPanel.dialog(activity).setTitle("Streamer HDMI port")
                    .setItems(new String[]{"HDMI 1", "HDMI 2"}, (d, which) -> {
                        if (update("input", which + 1) && socket.isReady()) connect();
                        showHomeAssistantSettings();
                    }).show()));
        }
        if (!preferences.optString("token").isEmpty()) {
            rows.add(new Row("Disconnect Home Assistant", () -> {
                socket.close();
                main.removeCallbacksAndMessages(null);
                clearTv();
                update("token", "");
                status = "Home Assistant disconnected";
                showHomeAssistantSettings();
            }));
        }
        showRows("Home Assistant", rows, this::showSettings);
    }

    private void showSoundbarSettings() {
        SoundbarDirect bar = SoundbarDirect.get(activity);
        List<Row> rows = new ArrayList<>();
        if (!bar.configured()) {
            rows.add(new Row("Find the soundbar", this::findSoundbar));
            showRows("Soundbar", rows, this::showSettings);
            return;
        }
        rows.add(new Row(bar.name() + (bar.model().isEmpty() ? "" : " (" + bar.model() + ")") + " · " + bar.host(), this::explainSoundbar));
        rows.add(new Row("Soundbar is on TV HDMI " + bar.tvInput(), () -> LumaPanel.dialog(activity).setTitle("TV input the soundbar is on")
                .setItems(new String[]{"HDMI 1", "HDMI 2"}, (d, which) -> {
                    bar.setTvInput(which + 1);
                    buildTiles(true);
                    showSoundbarSettings();
                }).show()));
        for (String source : SoundbarDirect.INPUTS) {
            String plug = source.replace("HDMI_IN", "Soundbar HDMI ");
            rows.add(new Row(plug + " · " + (bar.inputShown(source) ? bar.inputName(source) + " · " + SoundbarDirect.modeName(bar.inputMode(source)) : "Hidden"),
                    () -> editSoundbarInput(source)));
        }
        rows.add(new Row("Sound for the TV and Streamer · " + SoundbarDirect.modeName(bar.tvMode()), () ->
                chooseSoundMode("Sound for the TV and Streamer", bar.tvMode(), mode -> { bar.setTvMode(mode); showSoundbarSettings(); })));
        rows.add(new Row("Forget the soundbar", () -> {
            bar.forget();
            buildTiles(true);
            showSoundbarSettings();
        }));
        showRows("Soundbar", rows, this::showSettings);
    }

    private void editSoundbarInput(String source) {
        SoundbarDirect bar = SoundbarDirect.get(activity);
        String plug = source.replace("HDMI_IN", "Soundbar HDMI ");
        String[] options = {"Rename (" + bar.inputName(source) + ")", "Sound mode · " + SoundbarDirect.modeName(bar.inputMode(source)),
                bar.inputShown(source) ? "Hide its tile" : "Show its tile"};
        LumaPanel.dialog(activity).setTitle(plug).setItems(options, (d, which) -> {
            if (which == 1) {
                chooseSoundMode("Sound mode for " + bar.inputName(source), bar.inputMode(source), mode -> {
                    bar.setInputMode(source, mode);
                    showSoundbarSettings();
                });
            } else if (which == 0) {
                edit("Name for " + plug, bar.inputName(source), false, value -> {
                    if (!value.trim().isEmpty()) bar.setInputName(source, value);
                    buildTiles(true);
                    showSoundbarSettings();
                });
            } else {
                bar.setInputShown(source, !bar.inputShown(source));
                buildTiles(true);
                showSoundbarSettings();
            }
        }).setNegativeButton("Back", (d, b) -> showSoundbarSettings()).show();
    }

    private void chooseSoundMode(String title, String current, Consumer<String> chosen) {
        String[] names = SoundbarDirect.MODE_NAMES.clone();
        for (int i = 0; i < names.length; i++) if (SoundbarDirect.MODES[i].equals(current)) names[i] = names[i] + " ✓";
        LumaPanel.dialog(activity).setTitle(title).setItems(names, (d, which) -> chosen.accept(SoundbarDirect.MODES[which]))
                .setNegativeButton("Back", (d, b) -> showSoundbarSettings()).show();
    }

    private void explainSoundbar() {
        LumaPanel.dialog(activity).setTitle("Soundbar")
                .setMessage("LumaX switches the TV and soundbar itself, and finds the soundbar again if its address changes.\n\n"
                        + "IP control must be on (SmartThings app → soundbar → settings).")
                .setPositiveButton("OK", (d, b) -> showSoundbarSettings()).show();
    }

    private void findSoundbar() {
        message("Looking for soundbars…");
        SoundbarDirect bar = SoundbarDirect.get(activity);
        bar.find(found -> {
            if (!active) return;
            if (found.isEmpty()) {
                LumaPanel.dialog(activity).setTitle("No soundbar found")
                        .setMessage("Check that the soundbar is on and on the same network.")
                        .setPositiveButton("OK", (d, b) -> showSoundbarSettings()).show();
                return;
            }
            String[] labels = new String[found.size()];
            for (int i = 0; i < labels.length; i++) labels[i] = found.get(i).name + (found.get(i).model.isEmpty() ? "" : " (" + found.get(i).model + ")");
            LumaPanel.dialog(activity).setTitle("Choose the soundbar").setItems(labels, (d, which) -> {
                bar.remember(found.get(which));
                if (directLinked()) bar.setTvInput(LumaLink.get(activity).input() == 2 ? 1 : 2);
                buildTiles(true);
                showSoundbarSettings();
            }).show();
        });
    }

    private void showRemoteSettings() {
        boolean homeShortcut = cache.getBoolean(LumaRemoteOverlay.ENABLED, false);
        boolean reverseLightKeys = LumaRoomControls.reverseLightKeys(activity, sharedSettings());
        boolean redirectGoogleHome = cache.getBoolean(HomeKeyService.REDIRECT_GOOGLE_HOME, true);
        boolean linkedToLg = paired() && !config.optBoolean("streamer_only");
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("Home button shortcuts · " + onOff(homeShortcut), () -> {
            cache.edit().putBoolean(LumaRemoteOverlay.ENABLED, !homeShortcut).apply();
            if (!HomeKeyService.applyLumaHomeShortcut() && !homeShortcut) {
                Intent settings = SystemSettings.intent(activity, Settings.ACTION_ACCESSIBILITY_SETTINGS);
                if (settings != null) {
                    message("Enable LumaX's Home key helper to use this shortcut.");
                    activity.startActivity(settings);
                    return;
                }
            }
            showRemoteSettings();
        }));
        rows.add(new Row("Use LumaX for Google TV Home · " + onOff(homeShortcut && redirectGoogleHome), () -> {
            if (!homeShortcut) { message("Turn on Home button shortcuts first."); return; }
            cache.edit().putBoolean(HomeKeyService.REDIRECT_GOOGLE_HOME, !redirectGoogleHome).apply();
            HomeKeyService.applyLumaHomeShortcut();
            showRemoteSettings();
        }));
        rows.add(new Row("Adjustable lights · " + (reverseLightKeys ? "Tap toggles, hold adjusts" : "Tap adjusts, hold toggles"), () -> {
            if (linkedToLg && config.optBoolean("quick_hold_confirm"))
                saveLgSetting("reverse_light_keys", !reverseLightKeys, this::showRemoteSettings);
            else {
                cache.edit().putBoolean(LumaRoomControls.REVERSE_LIGHT_KEYS, !reverseLightKeys).apply();
                showRemoteSettings();
            }
        }));
        JSONObject room = sharedSettings();
        boolean tapOpensHome = LumaLink.get(activity).homeSwap();
        rows.add(new Row(0, "Tap Home opens", tapOpensHome ? "Home" : "Room controls",
                () -> { LumaLink.get(activity).setHomeSwap(!tapOpensHome); showRemoteSettings(); }));
        boolean tap = "tap".equals(room.optString("voice_mode"));
        rows.add(new Row(0, "Mic button", tap ? "Tap to speak" : "Hold to speak", () -> saveLgSetting("voice_mode", tap ? "hold" : "tap", this::showRemoteSettings)));
        boolean spoken = room.optBoolean("voice_reply", true);
        rows.add(new Row(0, "Spoken responses", onOff(spoken), () -> saveLgSetting("voice_reply", !spoken, this::showRemoteSettings)));
        rows.add(new Row(0, "Assist reply speaker", room.optString("voice_reply_speaker").isEmpty() ? "Device audio" : "External speaker", this::chooseReplySpeaker));
        boolean always = "always".equals(room.optString("voice_reply_output"));
        rows.add(new Row(0, "Use reply speaker", always ? "Always" : "Only when TV is off",
                () -> saveLgSetting("voice_reply_output", always ? "tv_off" : "always", this::showRemoteSettings)));
        rows.add(new Row("Default assistant", this::chooseAssistant));
        String cec = cecAdvice();
        if (!cec.isEmpty()) rows.add(new Row("Streamer sleeps on other inputs · How to fix", () ->
                LumaPanel.dialog(activity).setTitle("HDMI-CEC").setMessage(cec)
                        .setPositiveButton("OK", (d, b) -> showRemoteSettings()).show()));
        showRows("Remote and assistant", rows, this::showSettings);
    }

    private void chooseReplySpeaker() {
        if (!paired()) { message("Choose a Luma Home room first."); return; }
        socket.request("get_states", json(), result -> {
            if (result == null || !active) return;
            List<String> names = new ArrayList<>(), ids = new ArrayList<>();
            names.add("Device audio (no external speaker)"); ids.add("");
            JSONArray states = array(result);
            for (int i = 0; i < states.length(); i++) {
                JSONObject state = states.optJSONObject(i);
                if (state == null || !state.optString("entity_id").startsWith("media_player.")) continue;
                JSONObject attrs = state.optJSONObject("attributes");
                if (attrs != null && "tv".equals(attrs.optString("device_class"))) continue;
                ids.add(state.optString("entity_id")); names.add(entityLabel(state));
            }
            showSidePanel(LumaPanel.dialog(activity).setTitle("Assist reply speaker")
                    .setItems(names.toArray(new String[0]), (dialog, which) ->
                            saveLgSetting("voice_reply_speaker", ids.get(which), this::showRemoteSettings)));
        });
    }

    private void saveLgSetting(String key, Object value, Runnable returnToSettings) {
        if (SharedSettings.KEYS.contains(key)) {
            shared.set(activity, key, value);
            if (active) returnToSettings.run();
            return;
        }
        String tv = preferences.optString("tv");
        socket.request("luma_home/config/set", json("tv_id", tv, "settings", json(key, value)), result -> {
            if (result != null) receiveConfig(tv, result);
            else message("Could not apply the LG setting. Check the TV and Home Assistant connection.");
            if (active) returnToSettings.run();
        });
    }

    private void showHiddenApps() {
        List<String> packages = new ArrayList<>(LibraryApps.loadRemoved(activity));
        if (packages.isEmpty()) {
            message(activity.getString(R.string.lumax_no_hidden_apps));
            showApps();
            return;
        }
        List<String> names = new ArrayList<>();
        packages.sort(String.CASE_INSENSITIVE_ORDER);
        for (String pkg : packages) {
            String name = null;
            for (AppAdapter.Entry tile : tiles) {
                if (tile.pkg.equals(pkg)) {
                    name = tile.label;
                    break;
                }
            }
            if (name == null) {
                PackageManager pm = activity.getPackageManager();
                try {
                    name = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
                } catch (PackageManager.NameNotFoundException missing) {
                    name = pkg.startsWith(REMOTE + "app.") ? pkg.substring((REMOTE + "app.").length()) : pkg;
                }
            }
            names.add(activity.getString(R.string.lumax_show_app, name));
        }
        showSidePanel(LumaPanel.dialog(activity).setTitle(R.string.lumax_hidden_apps)
                .setItems(names.toArray(new String[0]), (dialog, selected) -> {
                    if (LibraryApps.restoreShortcut(activity, packages.get(selected))) tilesChanged.run();
                    else message(activity.getString(R.string.library_save_failed));
                    showHiddenApps();
                }).setNegativeButton("Back", (dialog, selected) -> showApps()));
    }

    private void softwareUpdate() {
        LumaUpdate.Release pending = update.available();
        if (pending != null) { confirmUpdate(pending); return; }
        message("Checking for updates…");
        update.check(release -> {
            if (!active) return;
            if (release == null) message("LumaX is up to date.");
            else confirmUpdate(release);
        }, this::message);
    }

    private void confirmUpdate(LumaUpdate.Release release) {
        LumaPanel.dialog(activity).setTitle("Update LumaX to " + release.version + "?")
                .setMessage("Your settings and Home Assistant connection are kept. Android asks you to confirm the install.")
                .setPositiveButton("Update", (dialog, button) -> update.install(release, this::message))
                .setNegativeButton("Later", null).show();
    }

    private void findHomeAssistant() {
        message("Looking for Home Assistant…");
        new LumaDiscovery(activity, hosts -> {
            if (!active || activity.isFinishing()) return;
            if (hosts.isEmpty()) { editAddress(); return; }
            List<String> labels = new ArrayList<>();
            for (LumaDiscovery.Host host : hosts) labels.add(host.name + "  ·  " + host.address);
            LumaPanel.dialog(activity).setTitle("Choose Home Assistant")
                    .setItems(labels.toArray(new String[0]), (dialog, row) -> {
                        saveAddress(hosts.get(row).address);
                        if (!hosts.get(row).uuid.isEmpty()) update("ha_uuid", hosts.get(row).uuid);
                    })
                    .setNeutralButton("Enter address", (dialog, button) -> editAddress())
                    .setNegativeButton("Cancel", null).show();
        }).start();
    }

    private void editAddress() {
        edit("Home Assistant address", preferences.optString("url"), false, this::saveAddress);
    }

    private void saveAddress(String address) {
        try {
            java.net.URI endpoint = LumaSocket.endpoint(address);
            String normalized = (endpoint.getScheme().equals("wss") ? "https" : "http") + "://" + endpoint.getRawAuthority();
            if (!normalized.equals(preferences.optString("url"))) {
                socket.close();
                main.removeCallbacksAndMessages(null);
                put(preferences, "token", "");
                preferences.remove("ha_uuid");
                clearTv();
                status = "Home Assistant disconnected";
            }
            update("url", normalized);
            showSettings();
        } catch (IllegalArgumentException error) { message("Enter a valid Home Assistant address."); }
    }

    private void clearTv() {
        preferences.remove("tv");
        for (String kind : SENSOR_KEYS) preferences.remove("sensor_" + kind);
        config = json();
        cachedConfig = "{}";
        devices = new JSONArray();
        iconVersion = iconTv = iconRequest = "";
        lgIcons = json();
        cache.edit().remove("catalog").remove("lg-icons").remove("lg-icons-version").remove("lg-icons-tv")
                .remove("assist-pipeline").apply();
        buildTiles(true);
        renderReadings(new JSONArray());
    }

    private void chooseTv() {
        List<String> labels = new ArrayList<>(), ids = new ArrayList<>();
        labels.add("Streamer only without a Luma Home room"); ids.add("standalone");
        for (int i = 0; i < devices.length(); i++) {
            JSONObject device = devices.optJSONObject(i);
            if (device == null) continue;
            ids.add(device.optString("tv_id"));
            labels.add(device.optString("name", "Luma Home") + (device.optBoolean("streamer_only") ? " · Streamer" : " · LG TV"));
        }
        LumaPanel.dialog(activity).setTitle("Choose a Luma Home room").setItems(labels.toArray(new String[0]), (dialog, row) -> {
            if (!ids.get(row).equals(preferences.optString("tv"))) shared.forgetPending();
            if (update("tv", ids.get(row))) {
                buildTiles(true);
                renderReadings(new JSONArray());
                connect();
            }
        }).show();
    }

    private void chooseSensor(int index) {
        if (!socket.isReady()) { message("Connect Home Assistant first."); return; }
        socket.request("get_states", json(), result -> {
            if (!active || result == null) return;
            JSONArray states = array(result);
            List<String> labels = new ArrayList<>(), ids = new ArrayList<>();
            labels.add("None"); ids.add("");
            for (int i = 0; i < states.length(); i++) {
                JSONObject state = states.optJSONObject(i);
                JSONObject a = state == null ? null : state.optJSONObject("attributes");
                if (a == null || !SENSOR_CLASSES[index].equals(a.optString("device_class"))) continue;
                String id = state.optString("entity_id");
                labels.add(a.optString("friendly_name", id)); ids.add(id);
            }
            LumaPanel.dialog(activity).setTitle(SENSOR_NAMES[index]).setItems(labels.toArray(new String[0]),
                    (dialog, row) -> {
                        shared.set(activity, SENSOR_KEYS[index], ids.get(row));
                    }).show();
        });
    }

    private JSONArray controlIds() { return array(sharedSettings().opt("controls")); }

    boolean hasControls() { return controlIds().length() > 0; }

    void showCameras() {
        if (!socket.isReady()) { message("Connect Home Assistant first."); return; }
        media.chooseCamera(socket, preferences.optString("url"), preferences.optString("token"));
    }

    void showAssist() {
        media.startAssist(socket, preferences.optString("url"), preferences.optString("token"),
                paired() ? preferences.optString("tv") : "", sharedSettings());
    }

    private void chooseAssistant() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            RoleManager roles = activity.getSystemService(RoleManager.class);
            if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT)
                    && !roles.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                Intent choose = roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT);
                if (choose.resolveActivity(activity.getPackageManager()) != null) {
                    activity.startActivityForResult(choose, 8943);
                    return;
                }
            }
        }
        openAndroidDefaults(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS);
    }

    private void openAndroidDefaults(String action) {
        try {
            activity.startActivity(SystemSettings.intent(activity, action));
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            message("Open Android Settings → Apps → Default apps to change this setting.");
        }
    }

    private void configureControls() {
        if (!socket.isReady()) { message("Connect Home Assistant first."); return; }
        socket.request("get_states", json(), result -> {
            if (!active || result == null) return;
            new LumaControlPicker(activity, array(result), controlIds(), paired(), this::saveControls).show();
        });
    }

    private void saveControls(JSONArray ids) {
        shared.set(activity, "controls", ids);
    }

    void showControls() {
        boolean linked = paired();
        roomControls.show(linked ? preferences.optString("tv") : "", controlIds(), sharedSettings());
    }

    void edit(String title, String old, boolean password, Consumer<String> save) {
        EditText field = new EditText(activity);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | (password ? InputType.TYPE_TEXT_VARIATION_PASSWORD : 0));
        field.setText(old);
        AlertDialog dialog = LumaPanel.dialog(activity).setTitle(title).setView(field)
                .setNegativeButton("Cancel", null).setPositiveButton("Save", (d, w) -> save.accept(field.getText().toString().trim())).create();
        if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
        field.requestFocus();
    }

    private boolean update(String key, Object value) {
        put(preferences, key, value);
        if (credentials.save(preferences.toString())) return true;
        preferences = parse(credentials.get());
        message("Could not save the setting.");
        return false;
    }

    private void message(String text) { Toast.makeText(activity, text, Toast.LENGTH_SHORT).show(); }
    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
    private static JSONArray array(Object value) { return value instanceof JSONArray ? (JSONArray) value : new JSONArray(); }
    private static JSONObject parse(String value) { try { return new JSONObject(value); } catch (JSONException error) { return json(); } }
}
