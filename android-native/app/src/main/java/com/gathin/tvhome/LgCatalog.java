package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The LG TV's apps for the Streamer launcher, read from the TV itself over its paired control API
 * ({@code listLaunchPoints}: what the LG home bar shows), with their icons. No Home Assistant involved.
 * Kept on disk so tiles show at once after a restart, and refreshed at most every ten minutes.
 */
final class LgCatalog {
    private static final String TAG = "LgCatalog";
    private static final String PREFS = "lg_catalog";
    private static final long REFRESH_MS = 10 * 60_000L;
    private static LgCatalog instance;

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService icons = Executors.newSingleThreadExecutor();
    private boolean loading;

    static synchronized LgCatalog get(Context context) {
        if (instance == null) instance = new LgCatalog(context.getApplicationContext());
        return instance;
    }

    private LgCatalog(Context context) {
        this.context = context;
        this.prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** [{id, title}] as last read from the TV; empty before the first read. */
    JSONArray apps() { return parseArray(prefs.getString("apps", "[]")); }

    /** data:image/png;base64 icons by app id. */
    JSONObject icons() { return LumaLink.parse(prefs.getString("icons", "{}")) == null ? new JSONObject()
            : LumaLink.parse(prefs.getString("icons", "{}")); }

    void forget() { prefs.edit().clear().apply(); }

    /** Reads the app list again if it is older than ten minutes (or {@code force}); {@code changed} runs on
     *  the UI thread when the list or an icon changed. */
    void refresh(boolean force, Runnable changed) {
        long age = System.currentTimeMillis() - prefs.getLong("read_at", 0);
        if (loading || (!force && age < REFRESH_MS)) return;
        LgDirect lg = LgDirect.get(context);
        if (!lg.enabled() || !lg.paired()) return;
        loading = true;
        lg.query("com.webos.applicationManager/listLaunchPoints", new JSONObject(), (body, error) -> {
            loading = false;
            if (body == null) { Log.d(TAG, "Could not read the TV's apps: " + error); return; }
            JSONArray points = body.optJSONArray("launchPoints");
            if (points == null) return;
            JSONArray apps = new JSONArray();
            JSONObject wanted = new JSONObject();
            for (int i = 0; i < points.length(); i++) {
                JSONObject point = points.optJSONObject(i);
                if (point == null) continue;
                String id = point.optString("id");
                if (!id.matches("[A-Za-z0-9._-]+") || id.startsWith("com.webos.app.hdmi") || id.startsWith(LumaLink.LUMA_APP))
                    continue;
                apps.put(LgDirect.json("id", id, "title", point.optString("title", id)));
                String icon = point.optString("largeIcon", point.optString("icon"));
                if (icon.startsWith("http")) LumaSocket.put(wanted, id, icon);
            }
            boolean listChanged = !apps.toString().equals(prefs.getString("apps", ""));
            prefs.edit().putString("apps", apps.toString()).putLong("read_at", System.currentTimeMillis()).apply();
            if (listChanged) changed.run();
            fetchIcons(wanted, changed);
        });
    }

    /** Downloads icons it does not have yet, as small PNGs the tiles can draw. */
    private void fetchIcons(JSONObject wanted, Runnable changed) {
        JSONObject have = icons();
        icons.execute(() -> {
            boolean added = false;
            for (java.util.Iterator<String> it = wanted.keys(); it.hasNext(); ) {
                String id = it.next();
                if (have.has(id)) continue;
                String data = pngData(wanted.optString(id));
                if (data == null) continue;
                LumaSocket.put(have, id, data);
                added = true;
            }
            if (!added) return;
            prefs.edit().putString("icons", have.toString()).apply();
            main.post(changed);
        });
    }

    private static String pngData(String url) {
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(5000);
            byte[] bytes;
            try (InputStream in = connection.getInputStream()) { bytes = Streams.readAll(in); }
            finally { connection.disconnect(); }
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bitmap == null) return null;
            int max = Math.max(bitmap.getWidth(), bitmap.getHeight());
            if (max > 256) {
                float scale = 256f / max;
                bitmap = Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(bitmap.getWidth() * scale)),
                        Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray parseArray(String text) {
        try { return new JSONArray(text); } catch (Exception e) { return new JSONArray(); }
    }
}
