package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class NightClockTest {
    private static JSONObject settings(String mode, String from, String to) throws Exception {
        return new JSONObject().put("night_clock", mode).put("night_from", from).put("night_to", to);
    }

    @Test
    public void offShowsTheTime() throws Exception {
        assertNull(NightClock.text(new JSONObject(), 2 * 60));
        assertNull(NightClock.text(settings("off", "00:00", "06:00"), 2 * 60));
    }

    @Test
    public void windowOverMidnight() throws Exception {
        JSONObject s = settings("late", "23:30", "06:00");
        assertNull(NightClock.text(s, 23 * 60 + 29));
        assertEquals("LA:TE", NightClock.text(s, 23 * 60 + 30));
        assertEquals("LA:TE", NightClock.text(s, 3 * 60));
        assertNull(NightClock.text(s, 6 * 60));
    }

    @Test
    public void windowWithinOneDay() throws Exception {
        JSONObject s = settings("bed", "01:00", "05:00");
        assertNull(NightClock.text(s, 0));
        assertEquals("Go to bed", NightClock.text(s, 60));
        assertNull(NightClock.text(s, 5 * 60));
    }

    @Test
    public void brokenTimesShowTheTime() throws Exception {
        assertNull(NightClock.text(settings("late", "25:00", "06:00"), 2 * 60));
        assertNull(NightClock.text(settings("late", "02:00", "02:00"), 2 * 60));
    }

    @Test
    public void onlyTimeClocksChange() {
        assertTrue(NightClock.showsTime("h:mm", "HH:mm"));
        assertTrue(NightClock.showsTime("a", ""));
        assertFalse(NightClock.showsTime("EEEE d MMMM", "EEEE d MMMM"));
    }
}
