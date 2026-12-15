package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.neovisionaries.ws.client.WebSocket;
import com.neovisionaries.ws.client.WebSocketAdapter;
import com.neovisionaries.ws.client.WebSocketFactory;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Talks to the LG TV's own network control API (the "second screen" API that Home Assistant's LG
 * integration also uses), so HDMI switching and app launches keep working while Home Assistant is down.
 *
 * <p>The TV is found on the network by its SSDP identity, never by a fixed IP address, so a DHCP change
 * is followed automatically. The first command shows LG's own "allow this device" prompt on the TV; the
 * key it returns and the TV's certificate fingerprint are kept, and a TV presenting another certificate
 * at the saved identity is refused. The pairing manifest in {@code res/raw/lg_register.json} comes from
 * aiowebostv (Apache License 2.0), the library behind Home Assistant's LG webOS integration.
 *
 * <p>Callbacks run on the UI thread. Each command opens a short connection; nothing stays connected.
 */
final class LgDirect {
    private static final String TAG = "LgDirect";
    private static final String PREFS = "lg_direct";
    private static final String SSDP_ST = "urn:lge-com:service:webos-second-screen:1";
    private static final int PAIR_TIMEOUT_S = 60, REPLY_TIMEOUT_S = 8;
    private static LgDirect instance;

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** Result of a command: ok, or a short message for the person holding the remote. */
    interface Done { void done(boolean ok, String message); }

    static synchronized LgDirect get(Context context) {
        if (instance == null) instance = new LgDirect(context.getApplicationContext());
        return instance;
    }

    private LgDirect(Context context) {
        this.context = context;
        this.prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    boolean enabled() { return prefs.getBoolean("enabled", true); }
    void setEnabled(boolean on) { prefs.edit().putBoolean("enabled", on).apply(); }
    boolean paired() { return !prefs.getString("client_key", "").isEmpty() && !prefs.getString("uuid", "").isEmpty(); }
    String host() { return prefs.getString("host", ""); }

    /** Forget the TV: the next command pairs again (and shows the TV's prompt). */
    void forget() { prefs.edit().remove("uuid").remove("host").remove("client_key").remove("cert").remove("scheme").apply(); }

    void switchInput(int port, Done done) {
        request("tv/switchInput", json("inputId", "HDMI_" + port), done);
    }

    /** Launches an LG app the same way Home Assistant does: through the Luma Home TV app. */
    /** Launches an LG app through Luma Home when it is on the TV (it closes its overlays first), else with the
     *  TV's own launcher. */
    void launchApp(String appId, Done done) {
        request("system.launcher/launch", json("id", "com.spinoff.lumahome",
                "params", json("luma", "app", "app_id", appId)), (ok, error) -> {
            if (ok) { done.done(true, null); return; }
            request("system.launcher/launch", json("id", appId), done);
        });
    }

    void request(String uri, JSONObject payload, Done done) {
        query(uri, payload, (body, error) -> done.done(body != null, error));
    }

    /** Like request, but hands back the TV's reply (null with a message when it failed). */
    void query(String uri, JSONObject payload, java.util.function.BiConsumer<JSONObject, String> done) {
        if (!enabled()) { main.post(() -> done.accept(null, "Direct LG control is off.")); return; }
        worker.execute(() -> {
            String error = null;
            // The saved address first, straight away; a network search (2.5 s) only when that fails.
            List<Target> tried = new ArrayList<>();
            String uuid = prefs.getString("uuid", ""), host = host();
            if (!uuid.isEmpty() && !host.isEmpty()) {
                Target saved = new Target(uuid, host);
                tried.add(saved);
                try {
                    JSONObject body = send(saved, uri, payload);
                    JSONObject result = body == null ? new JSONObject() : body;
                    main.post(() -> done.accept(result, null));
                    return;
                } catch (PairingRefused e) {
                    String why = e.getMessage();
                    main.post(() -> done.accept(null, why));
                    return;
                } catch (Exception e) {
                    error = e.getMessage();
                    Log.d(TAG, "request via saved " + host + " failed: " + e);
                }
            }
            for (Target target : candidates()) {
                if (tried.stream().anyMatch(t -> t.host.equals(target.host) && t.uuid.equals(target.uuid))) continue;
                try {
                    JSONObject body = send(target, uri, payload);
                    remember(target);
                    JSONObject result = body == null ? new JSONObject() : body;
                    main.post(() -> done.accept(result, null));
                    return;
                } catch (Exception e) {
                    error = e.getMessage();
                    Log.d(TAG, "request via " + target.host + " failed: " + e);
                }
            }
            String message = error == null ? "The LG TV was not found on the network." : error;
            main.post(() -> done.accept(null, message));
        });
    }

    /** Asks the TV which app or input is in front (for example com.webos.app.hdmi2). */
    void foregroundApp(Consumer<String> done) {
        query("com.webos.applicationManager/getForegroundAppInfo", new JSONObject(),
                (body, error) -> done.accept(body == null ? null : body.optString("appId")));
    }

    /** Opens Luma's quick panel (Room controls) over whatever the TV shows. */
    void openQuickPanel(Done done) {
        request("system.launcher/launch", json("id", LumaLink.OVERLAY,
                "params", json("quick", true, "toggle", false)), done);
    }

    /** A key the remote channel cannot express (long-press OK, close), delivered to the open quick panel. */
    void overlayKey(String key, Done done) {
        request("system.launcher/launch", json("id", LumaLink.OVERLAY, "params", json("remote_key", key)), done);
    }

    // ---- What the TV shows, live --------------------------------------------------------------------

    private final Object watchLock = new Object();
    private Consumer<String> watcher;
    private WebSocket watchSocket;
    private long watchBackoff = 2000;
    private volatile String foreground;

    /** The app or input in front on the TV as last reported, or null while unknown. */
    String foreground() { return foreground; }

    /** Keeps a socket open that reports every change of the app or input in front (com.webos.app.hdmi2, an LG
     *  app, the Luma overlay). Reconnects by itself, finding the TV again after an address change. Only for an
     *  already-paired TV: watching never shows the pairing prompt. Updates arrive on the UI thread. */
    void watchForeground(Consumer<String> listener) {
        synchronized (watchLock) {
            boolean start = watcher == null;
            watcher = listener;
            if (start) { watchBackoff = 2000; worker.execute(this::openWatch); }
        }
    }

    void stopWatching() {
        synchronized (watchLock) {
            watcher = null;
            if (watchSocket != null) watchSocket.disconnect();
            watchSocket = null;
        }
        main.removeCallbacks(rewatch);
        foreground = null;
    }

    private final Runnable rewatch = () -> worker.execute(this::openWatch);

    private void openWatch() {
        synchronized (watchLock) {
            if (watcher == null || (watchSocket != null && watchSocket.isOpen())) return;
        }
        if (!enabled() || !paired()) { scheduleRewatch(); return; }
        for (Target target : candidates()) {
            try {
                boolean wss = !"ws".equals(prefs.getString("scheme", "wss"));
                LinkedBlockingQueue<JSONObject> inbox = new LinkedBlockingQueue<>();
                WebSocket ws = socket(target, wss, inbox);
                ws.setPingInterval(30_000);   // notice a TV that went away instead of waiting forever
                ws.addListener(new WebSocketAdapter() {
                    @Override public void onTextMessage(WebSocket socket, String text) {
                        JSONObject message = LumaLink.parse(text);
                        if (message == null || !"fg".equals(message.optString("id"))) return;
                        JSONObject body = message.optJSONObject("payload");
                        String app = body == null ? "" : body.optString("appId");
                        if (app.isEmpty()) return;
                        foreground = app;
                        main.post(() -> { Consumer<String> to = watcher; if (to != null) to.accept(app); });
                    }
                    @Override public void onDisconnected(WebSocket socket, com.neovisionaries.ws.client.WebSocketFrame a,
                                                         com.neovisionaries.ws.client.WebSocketFrame b, boolean byServer) {
                        foreground = null;
                        scheduleRewatch();
                    }
                });
                ws.connect();
                if (wss) checkPin(target, ws);
                register(ws, inbox, true);
                remember(target);
                ws.sendText(json("id", "fg", "type", "subscribe",
                        "uri", "ssap://com.webos.applicationManager/getForegroundAppInfo").toString());
                synchronized (watchLock) {
                    if (watcher == null) { ws.disconnect(); return; }
                    watchSocket = ws;
                }
                watchBackoff = 2000;
                return;
            } catch (Exception e) {
                Log.d(TAG, "watch via " + target.host + " failed: " + e);
            }
        }
        scheduleRewatch();
    }

    private void scheduleRewatch() {
        synchronized (watchLock) { if (watcher == null) return; }
        main.removeCallbacks(rewatch);
        main.postDelayed(rewatch, watchBackoff);
        watchBackoff = Math.min(watchBackoff * 2, 60_000);
    }

    /** Same rule Home Assistant uses: forward remote keys only while the TV clearly shows something
     *  other than the Streamer's own HDMI input or Luma's overlay. */
    static boolean nativeTarget(String appId, int streamerPort) {
        if (appId == null || appId.isEmpty()) return false;
        if (appId.equals("com.spinoff.lumahome.overlay")) return false;
        return !appId.equals("com.webos.app.hdmi" + streamerPort);
    }

    // ---- Remote keys ------------------------------------------------------------------------------

    private final Object keyLock = new Object();
    private WebSocket keySession, pointer;

    /** Sends one remote button (UP, DOWN, LEFT, RIGHT, ENTER, BACK, HOME, EXIT) over a pointer socket that
     *  stays open while keys keep coming and closes after a minute of quiet, so key presses stay fast. */
    void sendButton(String name, Done done) {
        if (!enabled() || !paired()) { reply(done, false, "Direct LG control isn't paired."); return; }
        worker.execute(() -> {
            try {
                synchronized (keyLock) {
                    if (pointer == null || !pointer.isOpen()) openPointer();
                    pointer.sendText("type:button\nname:" + name + "\n\n");
                }
                main.removeCallbacks(closeKeys);
                main.postDelayed(closeKeys, 60_000);
                reply(done, true, null);
            } catch (Exception e) {
                closeKeysNow();
                reply(done, false, e.getMessage());
            }
        });
    }

    private final Runnable closeKeys = () -> worker.execute(this::closeKeysNow);

    private void closeKeysNow() {
        synchronized (keyLock) {
            if (pointer != null) pointer.disconnect();
            if (keySession != null) keySession.disconnect();
            pointer = keySession = null;
        }
    }

    private void openPointer() throws Exception {
        closeKeysNow();
        boolean wss = !"ws".equals(prefs.getString("scheme", "wss"));
        Target target = new Target(prefs.getString("uuid", ""), host());
        LinkedBlockingQueue<JSONObject> inbox = new LinkedBlockingQueue<>();
        WebSocket ws = socket(target, wss, inbox);
        try {
            ws.connect();
            if (wss) checkPin(target, ws);
            register(ws, inbox, true);
            ws.sendText(json("id", "ptr", "type", "request",
                    "uri", "ssap://com.webos.service.networkinput/getPointerInputSocket").toString());
            JSONObject body = await(inbox, "ptr", REPLY_TIMEOUT_S).optJSONObject("payload");
            String path = body == null ? "" : body.optString("socketPath");
            if (path.isEmpty()) throw new IllegalStateException("The LG TV did not open its remote control channel.");
            WebSocket keys = factory(path.startsWith("wss:")).createSocket(path);
            keys.connect();
            keySession = ws;
            pointer = keys;
        } catch (Exception e) {
            ws.disconnect();
            throw e;
        }
    }

    // ---- Finding the TV -------------------------------------------------------------------------

    static final class Target {
        final String uuid, host;
        Target(String uuid, String host) { this.uuid = uuid; this.host = host; }
    }

    /** The saved address first; then whatever SSDP finds, preferring the saved TV identity. */
    private List<Target> candidates() {
        List<Target> out = new ArrayList<>();
        String uuid = prefs.getString("uuid", ""), host = host();
        if (!uuid.isEmpty() && !host.isEmpty()) out.add(new Target(uuid, host));
        List<Target> found = discover(2500);
        for (Target t : found) if (!uuid.isEmpty() && uuid.equals(t.uuid) && !t.host.equals(host)) out.add(t);
        // Not paired yet: the Streamer sits on one TV; try what answered (an unknown TV only ever
        // shows a prompt, it never runs a command before someone accepts it there).
        if (uuid.isEmpty()) out.addAll(found);
        return out;
    }

    private void remember(Target target) {
        prefs.edit().putString("uuid", target.uuid).putString("host", target.host).apply();
    }

    static List<Target> discover(int timeoutMs) {
        List<Target> found = new ArrayList<>();
        String search = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: "
                + SSDP_ST + "\r\n\r\n";
        try (DatagramSocket socket = new DatagramSocket()) {
            byte[] bytes = search.getBytes(StandardCharsets.US_ASCII);
            InetAddress group = InetAddress.getByName("239.255.255.250");
            socket.send(new DatagramPacket(bytes, bytes.length, group, 1900));
            socket.send(new DatagramPacket(bytes, bytes.length, group, 1900));
            long end = System.currentTimeMillis() + timeoutMs;
            byte[] buffer = new byte[2048];
            while (System.currentTimeMillis() < end) {
                socket.setSoTimeout((int) Math.max(1, end - System.currentTimeMillis()));
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try { socket.receive(packet); } catch (SocketTimeoutException e) { break; }
                Target t = parseSsdp(new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8),
                        packet.getAddress().getHostAddress());
                if (t != null && found.stream().noneMatch(f -> f.uuid.equals(t.uuid))) found.add(t);
            }
        } catch (Exception e) {
            Log.d(TAG, "SSDP search failed: " + e);
        }
        return found;
    }

    /** Reads an SSDP reply: the TV's stable uuid from USN and the address it answered from. */
    static Target parseSsdp(String reply, String sender) {
        if (reply == null || !reply.toLowerCase(Locale.ROOT).contains("webos-second-screen")) return null;
        String uuid = null;
        for (String line : reply.split("\r?\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            if (line.substring(0, colon).trim().equalsIgnoreCase("USN")) {
                String usn = line.substring(colon + 1).trim();
                if (usn.toLowerCase(Locale.ROOT).startsWith("uuid:")) usn = usn.substring(5);
                int end = usn.indexOf("::");
                uuid = (end >= 0 ? usn.substring(0, end) : usn).trim();
            }
        }
        if (uuid == null || uuid.isEmpty() || sender == null || sender.isEmpty()) return null;
        return new Target(uuid, sender);
    }

    // ---- Talking to the TV ----------------------------------------------------------------------

    private JSONObject send(Target target, String uri, JSONObject payload) throws Exception {
        boolean preferWss = !"ws".equals(prefs.getString("scheme", "wss"));
        Exception first = null;
        for (boolean wss : preferWss ? new boolean[]{true, false} : new boolean[]{false, true}) {
            try {
                JSONObject body = exchange(target, wss, uri, payload);
                prefs.edit().putString("scheme", wss ? "wss" : "ws").apply();
                return body;
            } catch (PairingRefused e) {
                throw e;
            } catch (Exception e) {
                if (first == null) first = e;
            }
        }
        throw first;
    }

    private static final class PairingRefused extends Exception {
        PairingRefused(String message) { super(message); }
    }

    private JSONObject exchange(Target target, boolean wss, String uri, JSONObject payload) throws Exception {
        LinkedBlockingQueue<JSONObject> inbox = new LinkedBlockingQueue<>();
        WebSocket ws = socket(target, wss, inbox);
        try {
            ws.connect();
            if (wss) checkPin(target, ws);
            register(ws, inbox, true);
            ws.sendText(json("id", "cmd", "type", "request", "uri", "ssap://" + uri, "payload", payload).toString());
            JSONObject reply = await(inbox, "cmd", REPLY_TIMEOUT_S);
            JSONObject body = reply.optJSONObject("payload");
            if (!"response".equals(reply.optString("type")) || body == null || !body.optBoolean("returnValue", true)) {
                String why = reply.optString("error", body == null ? "" : body.optString("errorText"));
                throw new IllegalStateException(why.isEmpty() ? "The LG TV did not accept the command." : "The LG TV said: " + why);
            }
            return body;
        } finally {
            ws.disconnect();
        }
    }

    private static WebSocketFactory factory(boolean wss) throws Exception {
        WebSocketFactory factory = new WebSocketFactory().setConnectionTimeout(3000);
        if (wss) {
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, new TrustManager[]{TRUST_ANY}, null);   // the main socket is pinned after the handshake
            factory.setSSLContext(ssl).setVerifyHostname(false);
        }
        return factory;
    }

    private static WebSocket socket(Target target, boolean wss, LinkedBlockingQueue<JSONObject> inbox) throws Exception {
        WebSocket ws = factory(wss).createSocket((wss ? "wss://" : "ws://") + target.host + (wss ? ":3001" : ":3000"));
        ws.addListener(new WebSocketAdapter() {
            @Override public void onTextMessage(WebSocket socket, String text) {
                try { inbox.add(new JSONObject(text)); } catch (JSONException ignored) { }
            }
        });
        return ws;
    }

    private void register(WebSocket ws, LinkedBlockingQueue<JSONObject> inbox, boolean signed) throws Exception {
        ws.sendText(json("type", "register", "id", "reg", "payload",
                registration(manifest(), prefs.getString("client_key", ""), signed)).toString());
        while (true) {
            JSONObject message = await(inbox, "reg", PAIR_TIMEOUT_S);
            String type = message.optString("type");
            if ("registered".equals(type)) {
                String key = message.optJSONObject("payload") == null ? "" : message.optJSONObject("payload").optString("client-key");
                if (!key.isEmpty()) prefs.edit().putString("client_key", key).apply();
                return;
            }
            if ("error".equals(type)) {
                // Newer firmware rejects the signed manifest; aiowebostv retries unsigned the same way.
                if (signed) { register(ws, inbox, false); return; }
                prefs.edit().remove("client_key").apply();
                throw new PairingRefused("The LG TV refused LumaX. Accept the prompt on the TV, then try again.");
            }
            JSONObject body = message.optJSONObject("payload");
            if (body != null && "PROMPT".equals(body.optString("pairingType")))
                main.post(() -> android.widget.Toast.makeText(context, "Allow LumaX on your LG TV (prompt on the TV screen).",
                        android.widget.Toast.LENGTH_LONG).show());
        }
    }

    /** The registration payload: the saved key, and the signed or unsigned manifest. */
    static JSONObject registration(JSONObject base, String clientKey, boolean signed) throws JSONException {
        JSONObject payload = new JSONObject(base.toString());
        if (!signed) {
            JSONObject manifest = payload.getJSONObject("manifest");
            manifest.remove("signatures");
            JSONObject signedPart = (JSONObject) manifest.remove("signed");
            java.util.TreeSet<String> permissions = new java.util.TreeSet<>();
            JSONArray own = manifest.getJSONArray("permissions");
            for (int i = 0; i < own.length(); i++) permissions.add(own.getString(i));
            JSONArray extra = signedPart == null ? new JSONArray() : signedPart.getJSONArray("permissions");
            for (int i = 0; i < extra.length(); i++) permissions.add(extra.getString(i));
            manifest.put("permissions", new JSONArray(permissions));
        }
        if (clientKey != null && !clientKey.isEmpty()) payload.put("client-key", clientKey);
        return payload;
    }

    private JSONObject manifest() throws Exception {
        try (InputStream in = context.getResources().openRawResource(R.raw.lg_register)) {
            return new JSONObject(new String(Streams.readAll(in), StandardCharsets.UTF_8));
        }
    }

    private static JSONObject await(LinkedBlockingQueue<JSONObject> inbox, String id, int seconds) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (true) {
            long left = end - System.nanoTime();
            JSONObject message = left > 0 ? inbox.poll(left, TimeUnit.NANOSECONDS) : null;
            if (message == null) throw new IllegalStateException("The LG TV did not answer.");
            if (id.equals(message.optString("id"))) return message;
        }
    }

    /** Trust on first use: keep the certificate seen at first pairing and refuse any other one later. */
    private void checkPin(Target target, WebSocket ws) throws Exception {
        java.net.Socket raw = ws.getSocket();
        if (!(raw instanceof javax.net.ssl.SSLSocket)) return;
        SSLSession session = ((javax.net.ssl.SSLSocket) raw).getSession();
        Certificate[] chain = session.getPeerCertificates();
        String seen = fingerprint(chain[0].getEncoded());
        String saved = prefs.getString("cert", "");
        boolean sameTv = target.uuid.equals(prefs.getString("uuid", ""));
        if (saved.isEmpty() || !sameTv) prefs.edit().putString("cert", seen).apply();
        else if (!saved.equals(seen)) throw new PairingRefused("The LG TV's identity changed. Pair it again in LumaX settings.");
    }

    static String fingerprint(byte[] der) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(der)) out.append(String.format(Locale.ROOT, "%02x", b));
        return out.toString();
    }

    private static final X509TrustManager TRUST_ANY = new X509TrustManager() {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    };

    private void reply(Done done, boolean ok, String message) { main.post(() -> done.done(ok, message)); }

    static JSONObject json(Object... pairs) {
        JSONObject out = new JSONObject();
        try { for (int i = 0; i + 1 < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]); }
        catch (JSONException ignored) { }
        return out;
    }
}
