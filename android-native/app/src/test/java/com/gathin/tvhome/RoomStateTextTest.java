package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class RoomStateTextTest {
    @Test public void scenesShowNoTimestamp() {
        assertEquals("", LumaRoomControls.stateText("scene.evening", "2026-10-30T19:00:00+00:00"));
        assertEquals("", LumaRoomControls.stateText("script.good_night", "off"));
    }

    @Test public void wordsReadAsWords() {
        assertEquals("Closed", LumaRoomControls.stateText("cover.blind", "closed"));
        assertEquals("Heat cool", LumaRoomControls.stateText("climate.living", "heat_cool"));
    }
}
