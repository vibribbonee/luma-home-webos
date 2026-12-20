package com.gathin.tvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The shared Backdrop (Settings → Appearance), the same choices as Luma Home on the TV. Twilight is LumaX's own
 * dark home, so it draws nothing; the photos come from assets/backdrops, the others are the TV's gradients, and
 * a picture URL wins over all of them.
 */
final class LumaBackdrop {
    static final String[] THEMES = {"Twilight", "Forest", "Coast", "Dunes", "Alpine", "Midnight", "Aurora", "Ember", "Slate", "Clear"};

    private final Context context;
    private final FrameLayout root;
    private final ImageView view;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private String shown = "";

    LumaBackdrop(Context context, FrameLayout root) {
        this.context = context;
        this.root = root;
        view = new ImageView(context);
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.setVisibility(View.GONE);
    }

    /** @param haUrl Home Assistant's address, for a picture given as a Home Assistant path. */
    void apply(String theme, String picture, String haUrl) {
        String url = picture == null ? "" : picture.trim();
        if (url.startsWith("/") && haUrl != null && !haUrl.isEmpty()) url = haUrl.replaceAll("/+$", "") + url;
        if (!url.matches("(?i)^https?://.+")) url = "";
        String key = url.isEmpty() ? theme : url;
        if (key.equals(shown)) return;
        shown = key;
        if (view.getParent() == null) root.addView(view, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (!url.isEmpty()) { load(key, url, null); return; }
        Drawable gradient = gradient(theme);
        if (gradient != null) { show(gradient); return; }
        String asset = photo(theme);
        if (asset == null) { view.setImageDrawable(null); view.setVisibility(View.GONE); return; }
        load(key, null, asset);
    }

    private void load(String key, String url, String asset) {
        int width = context.getResources().getDisplayMetrics().widthPixels;
        loader.execute(() -> {
            Bitmap bitmap = null;
            try (InputStream in = asset != null ? context.getAssets().open(asset) : open(url)) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inPreferredConfig = Bitmap.Config.RGB_565;
                bitmap = BitmapFactory.decodeStream(in, null, options);
                if (bitmap != null && bitmap.getWidth() > width * 2) {
                    Bitmap scaled = Bitmap.createScaledBitmap(bitmap, width, bitmap.getHeight() * width / bitmap.getWidth(), true);
                    bitmap.recycle();
                    bitmap = scaled;
                }
            } catch (Exception | OutOfMemoryError ignored) { }
            Bitmap result = bitmap;
            main.post(() -> {
                if (!key.equals(shown)) return;
                if (result == null) { view.setVisibility(View.GONE); return; }
                view.setImageBitmap(result);
                // The TV's fade over photos (style.css .backdrop:after): the clock and names stay readable.
                view.setForeground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[]{0x50060e1d, 0x3008101d, 0xe0070e1a}));
                view.setVisibility(View.VISIBLE);
            });
        });
    }

    private static InputStream open(String url) throws java.io.IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        return connection.getInputStream();
    }

    private void show(Drawable drawable) {
        view.setForeground(null);
        view.setImageDrawable(drawable);
        view.setVisibility(View.VISIBLE);
    }

    private static String photo(String theme) {
        switch (theme) {
            case "Forest": case "Coast": case "Dunes": case "Alpine": case "Midnight":
                return "backdrops/" + theme.toLowerCase(java.util.Locale.ROOT) + ".jpg";
            default: return null;
        }
    }

    /** The TV's CSS gradients (style.css), drawn once as drawables. */
    private Drawable gradient(String theme) {
        switch (theme) {
            case "Aurora": return layers(linear(0xff0b1424, 0xff0a1a2a, 0xff07111d),
                    glow(0x1f7a6b, .20f, .10f, .55f), glow(0x5b4bb3, .80f, .20f, .55f));
            case "Ember": return layers(linear(0xff1d1020, 0xff120b16, 0xff120b16),
                    glow(0xd9784a, .75f, 0f, .55f), glow(0x7a2e4a, .15f, .30f, .60f));
            case "Slate": {
                GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xff2b3340, 0xff171c25, 0xff171c25});
                return g;
            }
            case "Clear": return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xff05080e, 0xff05080e});
            default: return null;
        }
    }

    private static Drawable linear(int top, int middle, int bottom) {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, middle, bottom});
    }

    private Drawable glow(int rgb, float x, float y, float size) {
        GradientDrawable g = new GradientDrawable();
        g.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        g.setColors(new int[]{0xff000000 | rgb, rgb & 0x00ffffff});
        g.setGradientCenter(x, y);
        g.setGradientRadius(context.getResources().getDisplayMetrics().widthPixels * size);
        return g;
    }

    private static Drawable layers(Drawable... drawables) { return new LayerDrawable(drawables); }
}
