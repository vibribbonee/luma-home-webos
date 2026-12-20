package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.junit.Test;

public class SharedSettingsTest {
    @Test public void tvTilesMapToTheTvsOwnIds() {
        assertEquals("youtube.leanback.v4", LumaHome.tvAppId("dev.lumax.remote.app.youtube.leanback.v4/Tile"));
        assertEquals("com.webos.app.hdmi2", LumaHome.tvAppId("dev.lumax.remote.input2"));
        assertNull(LumaHome.tvAppId("org.jellyfin.androidtv/.ui.Startup"));
        assertEquals("dev.lumax.remote.input1", LumaHome.tvTilePackage("com.webos.app.hdmi1"));
        assertEquals("dev.lumax.remote.app.netflix", LumaHome.tvTilePackage("netflix"));
        assertNull(LumaHome.tvTilePackage("luma:app/smarttube"));
    }

    @Test public void sameComparesValuesNotTypes() {
        assertTrue(SharedSettings.same(2, 2.0));
        assertTrue(SharedSettings.same(new JSONArray().put("a"), new JSONArray().put("a")));
        assertFalse(SharedSettings.same("Forest", "Coast"));
        assertFalse(SharedSettings.same(null, false));
    }
}
