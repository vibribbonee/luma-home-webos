package com.gathin.tvhome;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class LumaLinkTest {
    private static final String SECRET = "0000000000000000000000000000000000000000000000000000000000000000";
    private static final String BODY = "{\"view\":\"quick\"}";
    // The same vector is checked by the TV's lumax-link.py tests (tests/test_lumax_link.py).
    private static final String VECTOR = "f0ffc4172996539485853819ec217b73c0738743bd527cd48efb3b09d819ad0a";

    @Test public void signatureMatchesTheTvSide() {
        assertEquals(VECTOR, LumaLink.signature(SECRET, "1700000000", "0123456789abcdef", "/v1/home", BODY));
    }

    @Test public void anyChangeBreaksTheSignature() {
        assertTrue(LumaLink.signatureMatches(SECRET, "1700000000", "0123456789abcdef", "/v1/home", BODY, VECTOR));
        assertTrue("hex case does not matter", LumaLink.signatureMatches(SECRET, "1700000000", "0123456789abcdef", "/v1/home", BODY, VECTOR.toUpperCase()));
        assertFalse(LumaLink.signatureMatches(SECRET, "1700000001", "0123456789abcdef", "/v1/home", BODY, VECTOR));
        assertFalse(LumaLink.signatureMatches(SECRET, "1700000000", "0123456789abcdee", "/v1/home", BODY, VECTOR));
        assertFalse(LumaLink.signatureMatches(SECRET, "1700000000", "0123456789abcdef", "/v1/ping", BODY, VECTOR));
        assertFalse(LumaLink.signatureMatches(SECRET, "1700000000", "0123456789abcdef", "/v1/home", "{\"view\":\"home\"}", VECTOR));
        assertFalse(LumaLink.signatureMatches("11" + SECRET.substring(2), "1700000000", "0123456789abcdef", "/v1/home", BODY, VECTOR));
        assertFalse("no secret, no access", LumaLink.signatureMatches("", "1700000000", "0123456789abcdef", "/v1/home", BODY, VECTOR));
        assertFalse(LumaLink.signatureMatches(SECRET, "1700000000", "0123456789abcdef", "/v1/home", BODY, null));
    }

    @Test public void requestsMustBeRecent() {
        assertTrue(LumaLink.freshTime("1700000000", 1700000060));
        assertTrue(LumaLink.freshTime("1700000060", 1700000000));
        assertFalse(LumaLink.freshTime("1700000000", 1700000061));
        assertFalse(LumaLink.freshTime("soon", 1700000000));
        assertFalse(LumaLink.freshTime(null, 1700000000));
    }

    @Test public void hdmiPortFromTheTvForegroundApp() {
        assertEquals(2, LumaLink.hdmiPort("com.webos.app.hdmi2"));
        assertEquals(1, LumaLink.hdmiPort("com.webos.app.hdmi1"));
        assertEquals(0, LumaLink.hdmiPort("com.spinoff.lumahome.overlay"));
        assertEquals(0, LumaLink.hdmiPort("youtube.leanback.v4"));
        assertEquals(0, LumaLink.hdmiPort(null));
    }

    @Test public void secretsAreLongAndFresh() {
        String one = LumaLink.newSecret(), two = LumaLink.newSecret();
        assertEquals(64, one.length());
        assertFalse(one.equals(two));
    }

    private static LinkServer.Request read(String raw) throws IOException {
        return LinkServer.Request.read(new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)));
    }

    @Test public void readsASignedRequest() throws IOException {
        LinkServer.Request request = read("POST /v1/home?x=1 HTTP/1.1\r\nHost: s\r\nX-Luma-Nonce: abc\r\nContent-Length: "
                + BODY.length() + "\r\n\r\n" + BODY);
        assertEquals("POST", request.method);
        assertEquals("/v1/home", request.path);
        assertEquals("abc", request.header("x-luma-nonce"));
        assertEquals("abc", request.header("X-Luma-Nonce"));
        assertEquals(BODY, request.body);
    }

    @Test public void refusesOversizedOrBrokenRequests() throws IOException {
        for (String raw : new String[]{
                "POST /v1/home HTTP/1.1\r\nContent-Length: 99999999\r\n\r\n",
                "POST /v1/home HTTP/1.1\r\nContent-Length: -1\r\n\r\n",
                "POST /v1/home HTTP/1.1\r\nContent-Length: ten\r\n\r\n",
                "GARBAGE\r\n\r\n",
                "POST /v1/home HTTP/1.1\r\nno colon here\r\n\r\n"}) {
            try { read(raw); fail("accepted: " + raw); }
            catch (IllegalArgumentException expected) { }
        }
        StringBuilder many = new StringBuilder("POST / HTTP/1.1\r\n");
        for (int i = 0; i < 60; i++) many.append("H").append(i).append(": x\r\n");
        try { read(many + "\r\n"); fail("too many headers"); }
        catch (IllegalArgumentException expected) { }
    }

    @Test(expected = IOException.class)
    public void refusesATruncatedBody() throws IOException {
        read("POST /v1/home HTTP/1.1\r\nContent-Length: 50\r\n\r\n{}");
    }
}
