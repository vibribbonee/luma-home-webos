package com.gathin.tvhome;

import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextClock;

import org.json.JSONObject;

import java.util.Calendar;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.Supplier;

/**
 * Settings → Appearance → Night clock, shared with Luma Home on the TV: between night_from and night_to the
 * clocks say "LA:TE" or "Go to bed" instead of the time (night_clock "late" or "bed"; "off" shows the time).
 * Only time clocks change; the date stays.
 */
final class NightClock {
    private final View root;
    private final Supplier<JSONObject> settings;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<TextClock, CharSequence[]> originals = new WeakHashMap<>();
    private String shown;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            update();
            handler.postDelayed(this, 15_000L);
        }
    };

    NightClock(View root, Supplier<JSONObject> settings) {
        this.root = root;
        this.settings = settings;
    }

    void start() {
        handler.removeCallbacks(tick);
        tick.run();
    }

    void stop() {
        handler.removeCallbacks(tick);
    }

    /** Shows the night text or the time again, as the settings and the time of day ask. */
    void update() {
        Calendar now = Calendar.getInstance();
        JSONObject s = settings.get();
        String text = text(s == null ? new JSONObject() : s, now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE));
        if (Objects.equals(text, shown)) return;
        shown = text;
        apply(root, text);
    }

    /** "LA:TE", "Go to bed", or null for the time, at minute of the day now. */
    static String text(JSONObject s, int now) {
        String mode = s.optString("night_clock", "off");
        if (!"late".equals(mode) && !"bed".equals(mode)) return null;
        int from = minutes(s.optString("night_from", "00:00")), to = minutes(s.optString("night_to", "06:00"));
        if (from < 0 || to < 0 || from == to) return null;
        boolean inside = from < to ? now >= from && now < to : now >= from || now < to;
        return inside ? ("late".equals(mode) ? "LA:TE" : "Go to bed") : null;
    }

    static int minutes(String time) {
        if (time == null || !time.matches("([01]\\d|2[0-3]):[0-5]\\d")) return -1;
        return Integer.parseInt(time.substring(0, 2)) * 60 + Integer.parseInt(time.substring(3));
    }

    /** A clock of the time (its pattern has minutes) or its AM/PM label, not a date. */
    static boolean showsTime(CharSequence format12, CharSequence format24) {
        String twelve = format12 == null ? "" : format12.toString(), day = format24 == null ? "" : format24.toString();
        return twelve.contains("mm") || day.contains("mm") || "a".equals(twelve);
    }

    private void apply(View view, String text) {
        if (view instanceof TextClock) {
            TextClock c = (TextClock) view;
            CharSequence[] saved = originals.get(c);
            if (saved == null) {
                if (text == null || !showsTime(c.getFormat12Hour(), c.getFormat24Hour())) return;
                saved = new CharSequence[]{c.getFormat12Hour(), c.getFormat24Hour()};
                originals.put(c, saved);
            }
            if (text == null) {
                c.setFormat12Hour(saved[0]);
                c.setFormat24Hour(saved[1]);
            } else {
                // The AM/PM label goes blank; the time shows the text, quoted so TextClock reads it as is.
                boolean label = "a".equals(String.valueOf(saved[0]));
                String pattern = label ? "" : "'" + text + "'";
                c.setFormat12Hour(pattern);
                c.setFormat24Hour(pattern);
            }
        } else if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) apply(g.getChildAt(i), text);
        }
    }
}
