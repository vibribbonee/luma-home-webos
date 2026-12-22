package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * The settings LumaX shares with Luma Home on the LG TV (docs/direct-link.md). Each side keeps its own copy with
 * the time of every change, and the newest change wins, so the two agree whether they talk over the direct link,
 * through Home Assistant, or both, and each keeps working while the other is off.
 *
 * Same list as SHARED in the TV's app.js and runtime-config.py; tests/test_shared_settings.py checks they match.
 */
final class SharedSettings {
    static final Set<String> KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "pins", "hidden_apps", "room", "temperature", "humidity", "co2", "controls", "tiles", "tilesize", "columns", "theme",
            "background", "hdmi1", "hdmi2", "idle", "climate", "home_swap", "home_button", "input_button_cycle",
            "microphone", "no_signal", "screensaver", "voice_mode", "voice_reply", "voice_reply_speaker",
            "voice_reply_output", "voice_listen_seconds", "voice_start_seconds", "voice_silence_seconds",
            "reverse_light_keys", "night_clock", "night_from", "night_to")));

    private static SharedSettings instance;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Runnable> listeners = new ArrayList<>();
    private JSONObject values, times;
    /** Keys changed here or by the TV that Home Assistant has not stored yet. */
    private final Set<String> pending = new HashSet<>();

    static synchronized SharedSettings get(Context context) {
        if (instance == null) instance = new SharedSettings(context.getApplicationContext());
        return instance;
    }

    private SharedSettings(Context context) {
        prefs = context.getSharedPreferences("lumax_shared", Context.MODE_PRIVATE);
        values = parse(prefs.getString("values", "{}"));
        times = parse(prefs.getString("times", "{}"));
        JSONArray waiting = parse(prefs.getString("pending", "[]"), new JSONArray());
        for (int i = 0; i < waiting.length(); i++) pending.add(waiting.optString(i));
    }

    synchronized JSONObject values() { return copy(values); }

    synchronized boolean has(String key) { return values.has(key); }

    /** A change made on this Streamer: kept here, sent to the TV, and to Home Assistant when it is reachable. */
    void set(Context context, String key, Object value) {
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (!KEYS.contains(key) || (values.has(key) && same(values.opt(key), value))) return;
            put(values, key, value);
            put(times, key, now);
            pending.add(key);
            save();
        }
        LumaLink.get(context).sendShared(LgDirect.json(key, value), LgDirect.json(key, now));
        changed();
    }

    /** An older LumaX kept these on its own: adopt them once, without overriding what is already shared. */
    synchronized void seed(String key, Object value) {
        if (!KEYS.contains(key) || values.has(key) || value == null) return;
        put(values, key, value);
        put(times, key, 1L);
        save();
    }

    /** Settings from the TV over the link; the newer of each wins. Returns whether anything changed. */
    boolean merge(JSONObject incoming, JSONObject stamps) {
        if (incoming == null || stamps == null) return false;
        boolean any = false;
        synchronized (this) {
            for (Iterator<String> it = incoming.keys(); it.hasNext(); ) {
                String key = it.next();
                long stamp = stamps.optLong(key, 0);
                if (!KEYS.contains(key) || stamp <= times.optLong(key, 0)) continue;
                put(values, key, incoming.opt(key));
                put(times, key, stamp);
                pending.add(key);
                any = true;
            }
            if (any) save();
        }
        if (any) changed();
        return any;
    }

    /** Home Assistant's copy of the room: taken unless this side has a change it has not had yet. Returns what
     *  changed, so the TV can hear about it over the link too. */
    JSONObject fromHomeAssistant(JSONObject settings) {
        JSONObject news = new JSONObject();
        if (settings == null) return news;
        long now = System.currentTimeMillis();
        synchronized (this) {
            for (String key : KEYS) {
                if (!settings.has(key) || pending.contains(key)) continue;
                Object value = settings.opt(key);
                if (same(values.opt(key), value)) continue;
                put(values, key, value);
                put(times, key, now);
                put(news, key, value);
            }
            if (news.length() > 0) save();
        }
        if (news.length() > 0) changed();
        return news;
    }

    synchronized long time(String key) { return times.optLong(key, 0); }

    /** The changes Home Assistant still needs, as a config/set patch; empty when there are none. */
    synchronized JSONObject pendingPatch() {
        JSONObject patch = new JSONObject();
        for (String key : pending) if (values.has(key)) put(patch, key, values.opt(key));
        return patch;
    }

    synchronized void stored(Collection<String> keys) {
        if (pending.removeAll(keys)) save();
    }

    /** Another Luma Home room was chosen: what was changed here belongs to the old room, so it is not sent. */
    synchronized void forgetPending() {
        if (pending.isEmpty()) return;
        pending.clear();
        save();
    }

    /** Everything, with times, for the TV (link push and its shared.json). */
    synchronized JSONObject forTv() {
        return LgDirect.json("values", copy(values), "times", copy(times));
    }

    synchronized String signature() { return times.toString(); }

    void listen(Runnable listener) {
        synchronized (listeners) { if (!listeners.contains(listener)) listeners.add(listener); }
    }

    void unlisten(Runnable listener) {
        synchronized (listeners) { listeners.remove(listener); }
    }

    private void changed() {
        List<Runnable> copy;
        synchronized (listeners) { copy = new ArrayList<>(listeners); }
        main.post(() -> { for (Runnable listener : copy) listener.run(); });
    }

    private void save() {
        prefs.edit().putString("values", values.toString()).putString("times", times.toString())
                .putString("pending", new JSONArray(pending).toString()).apply();
    }

    static boolean same(Object a, Object b) {
        if (a == null || a == JSONObject.NULL) return b == null || b == JSONObject.NULL;
        if (b == null || b == JSONObject.NULL) return false;
        if (a instanceof Number && b instanceof Number) return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        return String.valueOf(a).equals(String.valueOf(b));
    }

    private static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value == null ? JSONObject.NULL : value); } catch (JSONException ignored) { }
    }

    private static JSONObject copy(JSONObject source) { return parse(source.toString()); }

    private static JSONObject parse(String raw) {
        try { return new JSONObject(raw); } catch (JSONException e) { return new JSONObject(); }
    }

    private static JSONArray parse(String raw, JSONArray fallback) {
        try { return new JSONArray(raw); } catch (JSONException e) { return fallback; }
    }
}
