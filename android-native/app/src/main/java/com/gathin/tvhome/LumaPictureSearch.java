package com.gathin.tvhome;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Finds a tile picture on the web: Wikimedia Commons (logos, product photos; free to use) and the Steam store's
 * game banners. Neither needs an account or a key. Results show as a grid of thumbnails to pick with the remote.
 */
final class LumaPictureSearch {
    private static final String TAG = "LumaPicture";
    private static final String USER_AGENT = "LumaX (https://github.com/vibribbonee/luma-home-webos)";
    private final Activity activity;
    private final LumaTileArt artwork;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newFixedThreadPool(4);

    static final class Result {
        final String thumb, full;
        Bitmap preview;
        Result(String thumb, String full) { this.thumb = thumb; this.full = full; }
    }

    LumaPictureSearch(Activity activity, LumaTileArt artwork) {
        this.activity = activity;
        this.artwork = artwork;
    }

    /** Asks what to search for (starting from the tile's name), then shows what was found. */
    void start(String key, String title) {
        EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setText(title);
        input.setSelectAllOnFocus(true);
        LumaPanel.dialog(activity).setTitle("Search the web for a picture").setView(input)
                .setPositiveButton("Search", (d, b) -> {
                    String query = input.getText().toString().trim();
                    if (!query.isEmpty()) search(key, query);
                })
                .setNeutralButton(gridKey().isEmpty() ? "Add SteamGridDB key" : "SteamGridDB key", (d, b) -> editGridKey(key, title))
                .setNegativeButton("Cancel", null).show();
    }

    /** Optional: the person's own SteamGridDB API key, for its game banners and heroes. */
    private void editGridKey(String tileKey, String title) {
        EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("API key from steamgriddb.com → Preferences → API");
        LumaPanel.dialog(activity).setTitle("SteamGridDB key (optional)")
                .setMessage("With your own free SteamGridDB key, picture searches also show its banners and heroes. "
                        + "Leave it empty to remove the key.")
                .setView(input)
                .setPositiveButton("Save", (d, b) -> {
                    activity.getSharedPreferences("luma-native", Activity.MODE_PRIVATE).edit()
                            .putString("steamgriddb_key", input.getText().toString().trim()).apply();
                    start(tileKey, title);
                })
                .setNegativeButton("Cancel", (d, b) -> start(tileKey, title)).show();
    }

    private void search(String key, String query) {
        Toast.makeText(activity, "Searching for “" + query + "”…", Toast.LENGTH_SHORT).show();
        network.execute(() -> {
            List<Result> results = new ArrayList<>();
            String failure = null;
            // Best matches first: SteamGridDB (with the person's own key), Wikipedia's article picture, Steam's
            // game art, then Commons' wider search.
            String gridKey = gridKey();
            if (!gridKey.isEmpty()) {
                try { results.addAll(steamGridDb(query, gridKey)); } catch (Exception e) { failure = e.toString(); Log.d(TAG, "SteamGridDB: " + e); }
            }
            List<Result> steamMatches = new ArrayList<>(), steamOthers = new ArrayList<>();
            try { steam(query, steamMatches, steamOthers); } catch (Exception e) { failure = e.toString(); Log.d(TAG, "Steam: " + e); }
            results.addAll(steamMatches);
            try { results.addAll(wikipedia(query)); } catch (Exception e) { failure = e.toString(); Log.d(TAG, "Wikipedia: " + e); }
            try { results.addAll(commons(query)); } catch (Exception e) { failure = e.toString(); Log.d(TAG, "Commons: " + e); }
            results.addAll(steamOthers);
            String why = failure;
            main.post(() -> {
                if (results.isEmpty() && why != null) {
                    Toast.makeText(activity, "Picture search failed: " + why, Toast.LENGTH_LONG).show();
                    return;
                }
                show(key, query, results);
            });
        });
    }

    private String gridKey() {
        return activity.getSharedPreferences("luma-native", Activity.MODE_PRIVATE).getString("steamgriddb_key", "");
    }

    /** SteamGridDB's banners (920×430) and heroes for the best-matching game or app. Needs the person's own free
     *  API key (steamgriddb.com → Preferences → API). */
    static List<Result> steamGridDb(String query, String key) throws Exception {
        JSONObject search = new JSONObject(get("https://www.steamgriddb.com/api/v2/search/autocomplete/" + Uri.encode(query), key));
        JSONArray games = search.optJSONArray("data");
        List<Result> out = new ArrayList<>();
        for (int g = 0; games != null && g < games.length() && g < 2; g++) {
            int id = games.optJSONObject(g).optInt("id");
            for (String kind : new String[]{"grids/game/" + id + "?dimensions=920x430,460x215&types=static", "heroes/game/" + id + "?types=static"}) {
                JSONArray images = new JSONObject(get("https://www.steamgriddb.com/api/v2/" + kind, key)).optJSONArray("data");
                for (int i = 0; images != null && i < images.length() && i < 6; i++) {
                    JSONObject image = images.optJSONObject(i);
                    String full = image.optString("url"), thumb = image.optString("thumb", full);
                    if (!full.isEmpty()) out.add(new Result(thumb, full));
                }
            }
        }
        return out;
    }

    /** The main picture of the best-matching Wikipedia articles: product photos and logos. */
    static List<Result> wikipedia(String query) throws Exception {
        JSONObject reply = new JSONObject(get("https://en.wikipedia.org/w/api.php?action=query&format=json"
                + "&generator=search&gsrlimit=6&gsrsearch=" + Uri.encode(query)
                + "&prop=pageimages&piprop=thumbnail&pithumbsize=960"));
        JSONObject pages = reply.optJSONObject("query") == null ? null : reply.optJSONObject("query").optJSONObject("pages");
        List<JSONObject> ordered = new ArrayList<>();
        if (pages != null) for (java.util.Iterator<String> it = pages.keys(); it.hasNext(); ) ordered.add(pages.optJSONObject(it.next()));
        ordered.sort((a, b) -> Integer.compare(a.optInt("index"), b.optInt("index")));
        List<Result> out = new ArrayList<>();
        for (JSONObject page : ordered) {
            JSONObject thumb = page.optJSONObject("thumbnail");
            if (thumb == null || thumb.optString("source").isEmpty()) continue;
            out.add(new Result(thumb.optString("source"), thumb.optString("source")));
        }
        return out;
    }

    /** Steam store art; items whose name contains the search go to {@code matches}, the rest to {@code others}
     *  (a search for "Switch 2" also finds unrelated games with "Switch" in the name). */
    static void steam(String query, List<Result> matches, List<Result> others) throws Exception {
        String wanted = query.toLowerCase(java.util.Locale.ROOT).trim();
        JSONArray found = new JSONObject(get("https://store.steampowered.com/api/storesearch/?l=english&cc=US&term="
                + Uri.encode(query))).optJSONArray("items");
        for (int i = 0; found != null && i < found.length() && i < 6; i++) {
            JSONObject item = found.optJSONObject(i);
            boolean match = item.optString("name").toLowerCase(java.util.Locale.ROOT).contains(wanted);
            List<Result> into = match ? matches : others;
            for (Result r : steamArt(item.optInt("id"))) into.add(r);
        }
    }

    private static List<Result> steamArt(int id) {
        List<Result> out = new ArrayList<>();
        if (id <= 0) return out;
        String base = "https://cdn.akamai.steamstatic.com/steam/apps/" + id + "/";
        // The wide capsule fits a tile best; the library hero is the big banner behind a game in Steam.
        out.add(new Result(base + "capsule_616x353.jpg", base + "capsule_616x353.jpg"));
        out.add(new Result(base + "header.jpg", base + "library_hero.jpg"));
        return out;
    }

    /** Game banners from the Steam store search (all results, in Steam's order). */
    static List<Result> steam(String query) throws Exception {
        JSONObject reply = new JSONObject(get("https://store.steampowered.com/api/storesearch/?l=english&cc=US&term="
                + Uri.encode(query)));
        JSONArray items = reply.optJSONArray("items");
        List<Result> out = new ArrayList<>();
        for (int i = 0; items != null && i < items.length() && i < 6; i++) {
            int id = items.optJSONObject(i).optInt("id");
            if (id <= 0) continue;
            String base = "https://cdn.akamai.steamstatic.com/steam/apps/" + id + "/";
            // The wide capsule fits a tile best; the library hero is the big banner behind a game in Steam.
            out.add(new Result(base + "capsule_616x353.jpg", base + "capsule_616x353.jpg"));
            out.add(new Result(base + "header.jpg", base + "library_hero.jpg"));
        }
        return out;
    }

    /** Files on Wikimedia Commons; drawings (SVG logos) come back rendered as PNG. */
    static List<Result> commons(String query) throws Exception {
        JSONObject reply = new JSONObject(get("https://commons.wikimedia.org/w/api.php?action=query&format=json"
                + "&generator=search&gsrnamespace=6&gsrlimit=18&gsrsearch=" + Uri.encode(query)
                + "&prop=imageinfo&iiprop=url%7Cmime&iiurlwidth=960"));
        JSONObject pages = reply.optJSONObject("query") == null ? null : reply.optJSONObject("query").optJSONObject("pages");
        List<Result> out = new ArrayList<>();
        if (pages == null) return out;
        for (java.util.Iterator<String> it = pages.keys(); it.hasNext(); ) {
            JSONArray info = pages.optJSONObject(it.next()).optJSONArray("imageinfo");
            JSONObject image = info == null ? null : info.optJSONObject(0);
            if (image == null) continue;
            String mime = image.optString("mime");
            if (!(mime.startsWith("image/png") || mime.startsWith("image/jpeg") || mime.startsWith("image/svg")
                    || mime.startsWith("image/webp"))) continue;
            String thumb = image.optString("thumburl");
            if (thumb.isEmpty()) continue;
            out.add(new Result(thumb.replace("/960px-", "/320px-"), thumb));
        }
        return out;
    }

    private void show(String key, String query, List<Result> results) {
        if (activity.isFinishing()) return;
        if (results.isEmpty()) {
            Toast.makeText(activity, "Nothing found for “" + query + "”. Try other words.", Toast.LENGTH_LONG).show();
            return;
        }
        float density = activity.getResources().getDisplayMetrics().density;
        GridView grid = new GridView(activity);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing((int) (12 * density));
        grid.setVerticalSpacing((int) (12 * density));
        grid.setPadding((int) (16 * density), (int) (8 * density), (int) (16 * density), (int) (8 * density));
        grid.setSelector(R.drawable.luma_panel_focus);
        grid.setDrawSelectorOnTop(false);
        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return results.size(); }
            @Override public Object getItem(int i) { return results.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View reuse, ViewGroup parent) {
                ImageView image = reuse instanceof ImageView ? (ImageView) reuse : new ImageView(activity);
                image.setLayoutParams(new GridView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (96 * density)));
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                int pad = (int) (8 * density);
                image.setPadding(pad, pad, pad, pad);
                GradientDrawable back = new GradientDrawable();
                back.setColor(Color.argb(40, 255, 255, 255));
                back.setCornerRadius(10 * density);
                image.setBackground(back);
                Result result = results.get(i);
                image.setImageBitmap(result.preview);
                return image;
            }
        };
        grid.setAdapter(adapter);
        AlertDialog dialog = LumaPanel.dialog(activity).setTitle("Pick a picture").setView(grid)
                .setNegativeButton("Cancel", null).create();
        grid.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            choose(key, results.get(position));
        });
        dialog.show();
        grid.requestFocus();
        for (Result result : results) {
            network.execute(() -> {
                Bitmap bitmap = download(result.thumb, 320);
                if (bitmap == null) return;
                main.post(() -> { result.preview = bitmap; adapter.notifyDataSetChanged(); });
            });
        }
    }

    private void choose(String key, Result result) {
        network.execute(() -> {
            Bitmap bitmap = download(result.full, 960);
            main.post(() -> {
                if (bitmap == null) {
                    Toast.makeText(activity, "Could not download that picture.", Toast.LENGTH_SHORT).show();
                    return;
                }
                artwork.use(key, bitmap);
            });
        });
    }

    private static String get(String url) throws Exception { return get(url, null); }

    private static String get(String url, String bearer) throws Exception {
        return new String(fetch(url, bearer), StandardCharsets.UTF_8);
    }

    private static byte[] fetch(String url) throws Exception { return fetch(url, null); }

    private static byte[] fetch(String url, String bearer) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(8000);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        if (bearer != null) connection.setRequestProperty("Authorization", "Bearer " + bearer);
        if (bearer != null && connection.getResponseCode() == 401) throw new IllegalStateException("SteamGridDB refused the key");
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int n, total = 0;
            while ((n = in.read(buffer)) > 0) {
                total += n;
                if (total > 8 * 1024 * 1024) throw new IllegalStateException("Picture too large");
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } finally {
            connection.disconnect();
        }
    }

    /** A picture scaled down to at most {@code max} pixels on its long side; null when it could not be read. */
    static Bitmap download(String url, int max) {
        try {
            byte[] bytes = fetch(url);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
            options.inJustDecodeBounds = false;
            options.inSampleSize = 1;
            while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > max * 2) options.inSampleSize *= 2;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        } catch (Exception e) {
            return null;
        }
    }
}
