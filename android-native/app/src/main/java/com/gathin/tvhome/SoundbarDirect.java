package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * A Samsung soundbar's own IP control (JSON-RPC over HTTPS, port 1516), straight from LumaX: no Home Assistant.
 * The soundbar is known by its permanent device id from its zeroconf announcement ({@code _samsungmsf._tcp}),
 * never by a fixed IP: when the saved address stops answering, it is looked up again by that id.
 *
 * <p>IP control has to be switched on for the soundbar in the SmartThings app. The soundbar hands out one access
 * token at a time; when another app takes it, a new one is requested and the call is retried once.
 * Callbacks run on the UI thread.
 */
final class SoundbarDirect {
    private static final String TAG = "Soundbar";
    private static final String PREFS = "soundbar";
    static final String SERVICE = "_samsungmsf._tcp";
    /** The soundbar's inputs that tiles can switch to, with neutral default names. */
    static final String[] INPUTS = {"HDMI_IN1", "HDMI_IN2"};
    /** Sound modes the soundbar accepts over IP control, with their names; "" leaves the mode alone. */
    static final String[] MODES = {"", "STANDARD", "SURROUND", "GAME", "MUSIC", "DTS_VIRTUAL_X", "ADAPTIVE"};
    static final String[] MODE_NAMES = {"Unchanged", "Standard", "Surround", "Game", "Music", "DTS Virtual:X", "Adaptive Sound"};

    static String modeName(String mode) {
        for (int i = 0; i < MODES.length; i++) if (MODES[i].equals(mode)) return MODE_NAMES[i];
        return mode;
    }
    private static SoundbarDirect instance;

    interface Done { void done(boolean ok, String message); }

    static final class Found {
        final String id, host, name, model;
        Found(String id, String host, String name, String model) { this.id = id; this.host = host; this.name = name; this.model = model; }
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private String token;

    static synchronized SoundbarDirect get(Context context) {
        if (instance == null) instance = new SoundbarDirect(context.getApplicationContext());
        return instance;
    }

    private SoundbarDirect(Context context) {
        this.context = context;
        this.prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    boolean configured() { return !prefs.getString("id", "").isEmpty(); }
    String name() { return prefs.getString("name", "Soundbar"); }
    String model() { return prefs.getString("model", ""); }
    String host() { return prefs.getString("host", ""); }
    /** The TV's HDMI port the soundbar passes its picture through. */
    int tvInput() { return prefs.getInt("tv_input", 2); }
    void setTvInput(int port) { prefs.edit().putInt("tv_input", port).apply(); sync(); }
    String inputName(String source) {
        return prefs.getString("name:" + source, "Soundbar " + source.replace("HDMI_IN", "HDMI "));
    }
    void setInputName(String source, String name) {
        String clean = name.trim();
        prefs.edit().putString("name:" + source, clean.length() > 40 ? clean.substring(0, 40) : clean).apply();
        sync();
    }
    /** The sound mode for a device behind the soundbar (Game by default: these are mostly consoles). */
    String inputMode(String source) { return prefs.getString("mode:" + source, "GAME"); }
    void setInputMode(String source, String mode) { prefs.edit().putString("mode:" + source, mode).apply(); sync(); }
    /** The sound mode while the TV shows anything else (the Streamer, LG apps); "" leaves it alone. */
    String tvMode() { return prefs.getString("tv_mode", ""); }
    void setTvMode(String mode) { prefs.edit().putString("tv_mode", mode).apply(); sync(); }

    boolean inputShown(String source) { return prefs.getBoolean("show:" + source, true); }
    void setInputShown(String source, boolean shown) { prefs.edit().putBoolean("show:" + source, shown).apply(); sync(); }

    void remember(Found found) {
        prefs.edit().putString("id", found.id).putString("host", found.host).putString("name", found.name)
                .putString("model", found.model).remove("cert").apply();
        token = null;
        sync();
    }

    void forget() {
        prefs.edit().clear().apply();
        token = null;
        sync();
    }

    /** The setup a linked TV needs to show the same tiles (docs/direct-link.md); null when there is none. */
    Object forTv() {
        if (!configured()) return JSONObject.NULL;
        JSONArray inputs = new JSONArray();
        for (String source : INPUTS)
            inputs.put(LgDirect.json("source", source, "name", inputName(source), "shown", inputShown(source),
                    "mode", inputMode(source)));
        return LgDirect.json("id", prefs.getString("id", ""), "host", host(), "tv_input", tvInput(), "inputs", inputs,
                "tv_mode", tvMode());
    }

    /** Tells a linked TV about the change. */
    private void sync() {
        LumaLink link = LumaLink.get(context);
        if (link.linked()) link.push((ok, message) -> { if (!ok) Log.d(TAG, "TV not updated: " + message); });
    }

    /** The tiles to show, as {source, name} pairs. */
    List<String[]> tiles() {
        List<String[]> out = new ArrayList<>();
        if (!configured()) return out;
        for (String source : INPUTS) if (inputShown(source)) out.add(new String[]{source, inputName(source)});
        return out;
    }

    // ---- Switching -------------------------------------------------------------------------------

    /** Turns the soundbar on if needed and selects one of its inputs. */
    void select(String source, Done done) {
        worker.execute(() -> {
            String error = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    JSONObject power = call("powerControl", new JSONObject());
                    if (!"powerOn".equals(power.optString("power"))) {
                        call("powerControl", LgDirect.json("power", "powerOn"));
                        Thread.sleep(1500);
                    }
                    JSONObject result = call("inputSelectControl", LgDirect.json("inputSource", source));
                    if (!result.optBoolean("success", true)) throw new IllegalStateException("The soundbar does not offer that input.");
                    applyMode(inputMode(source));
                    post(done, true, null);
                    return;
                } catch (IpControlOff off) {
                    post(done, false, off.getMessage());
                    return;
                } catch (Exception e) {
                    error = e.getMessage();
                    Log.d(TAG, "select via " + host() + " failed: " + e);
                    // DHCP may have moved it: find it again by its id, then retry once.
                    if (attempt == 0 && !relocate()) break;
                }
            }
            post(done, false, error == null ? "The soundbar was not found on the network." : error);
        });
    }

    /** Sets a sound mode; the soundbar needs a moment after an input change before it takes one. */
    private void applyMode(String mode) {
        if (mode == null || mode.isEmpty()) return;
        try {
            Thread.sleep(800);
            call("soundModeControl", LgDirect.json("soundMode", mode));
        } catch (Exception e) {
            Log.d(TAG, "sound mode " + mode + " not applied: " + e.getMessage());
        }
    }

    /** The TV changed input: on the soundbar's input, use the mode of whatever the soundbar plays; anywhere else,
     *  the TV mode. Quietly does nothing when no mode is set or the soundbar is away. */
    void follow(int tvPort) {
        if (!configured()) return;
        worker.execute(() -> {
            try {
                if (tvPort == tvInput()) {
                    String source = call("inputSelectControl", new JSONObject()).optString("inputSource");
                    for (String known : INPUTS) if (known.equals(source)) applyMode(inputMode(known));
                } else {
                    applyMode(tvMode());
                }
            } catch (Exception e) {
                Log.d(TAG, "follow failed: " + e.getMessage());
            }
        });
    }

    static final class IpControlOff extends Exception {
        IpControlOff() { super("Turn on IP control for the soundbar in the SmartThings app."); }
    }

    private boolean relocate() {
        String id = prefs.getString("id", "");
        for (Found found : discover(4000)) {
            if (found.id.equals(id)) {
                if (!found.host.equals(host())) {
                    Log.d(TAG, "Soundbar moved to " + found.host);
                    prefs.edit().putString("host", found.host).apply();
                    token = null;
                    main.post(this::sync);
                }
                return true;
            }
        }
        return false;
    }

    private JSONObject call(String method, JSONObject params) throws Exception {
        if (token == null) token = newToken();
        for (int attempt = 0; ; attempt++) {
            JSONObject withToken = new JSONObject(params.toString()).put("AccessToken", token);
            JSONObject reply = post(LgDirect.json("jsonrpc", "2.0", "method", method, "id", 1, "params", withToken));
            if (reply.has("result")) return reply.getJSONObject("result");
            JSONObject error = reply.optJSONObject("error");
            if (error != null && error.optInt("code") == -32601) throw new IllegalStateException("The soundbar does not support " + method + ".");
            if (attempt > 0) throw new IllegalStateException("The soundbar refused " + method + ".");
            token = newToken();  // another app took the token
        }
    }

    private String newToken() throws Exception {
        JSONObject reply;
        try {
            reply = post(LgDirect.json("jsonrpc", "2.0", "method", "createAccessToken", "id", 1));
        } catch (BadRequest e) {
            throw new IpControlOff();
        }
        String value = reply.optJSONObject("result") == null ? "" : reply.optJSONObject("result").optString("AccessToken");
        if (value.isEmpty()) throw new IpControlOff();
        return value;
    }

    private static final class BadRequest extends Exception { }

    private JSONObject post(JSONObject body) throws Exception {
        String host = host();
        if (host.isEmpty()) throw new IllegalStateException("No soundbar chosen.");
        HttpsURLConnection connection = (HttpsURLConnection) new URL("https://" + host + ":1516/").openConnection();
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[]{TRUST_ANY}, null);  // self-signed; pinned below
        connection.setSSLSocketFactory(ssl.getSocketFactory());
        connection.setHostnameVerifier((name, session) -> true);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(5000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Accept", "application/json");
        try {
            connection.connect();
            pin(connection.getServerCertificates());
            try (OutputStream out = connection.getOutputStream()) { out.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            int status = connection.getResponseCode();
            if (status == 400) throw new BadRequest();
            if (status != 200) throw new IllegalStateException("The soundbar answered " + status + ".");
            try (InputStream in = connection.getInputStream()) {
                return new JSONObject(new String(Streams.readAll(in), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    /** Trust on first use: the certificate seen at first contact; another one at the same id is refused. */
    private void pin(Certificate[] chain) throws Exception {
        if (chain == null || chain.length == 0) return;
        String seen = LgDirect.fingerprint(chain[0].getEncoded());
        String saved = prefs.getString("cert", "");
        if (saved.isEmpty()) prefs.edit().putString("cert", seen).apply();
        else if (!saved.equals(seen)) throw new IllegalStateException("The soundbar's identity changed. Choose it again in LumaX settings.");
    }

    private static final X509TrustManager TRUST_ANY = new X509TrustManager() {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    };

    // ---- Finding it --------------------------------------------------------------------------------

    /** Samsung soundbars on the network (a Samsung TV announces itself the same way and is left out).
     *  Blocks for up to {@code timeoutMs}; call off the UI thread. */
    List<Found> discover(long timeoutMs) {
        List<Found> found = new ArrayList<>();
        NsdManager nsd = context.getSystemService(NsdManager.class);
        if (nsd == null) return found;
        List<NsdServiceInfo> services = new ArrayList<>();
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onServiceFound(NsdServiceInfo info) { Log.d(TAG, "found " + info.getServiceName()); synchronized (services) { services.add(info); } }
            @Override public void onServiceLost(NsdServiceInfo info) { }
            @Override public void onStartDiscoveryFailed(String type, int code) { Log.d(TAG, "discovery failed to start: " + code); }
            @Override public void onStopDiscoveryFailed(String type, int code) { }
            @Override public void onDiscoveryStarted(String type) { }
            @Override public void onDiscoveryStopped(String type) { }
        };
        try {
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, listener);
            Thread.sleep(timeoutMs);
        } catch (Exception e) {
            Log.d(TAG, "discovery failed: " + e);
        } finally {
            try { nsd.stopServiceDiscovery(listener); } catch (RuntimeException ignored) { }
        }
        List<NsdServiceInfo> copy;
        synchronized (services) { copy = new ArrayList<>(services); }
        java.util.Set<String> announced = new java.util.HashSet<>();
        for (NsdServiceInfo service : copy) announced.add(service.getServiceName().replaceFirst("^uuid:", ""));
        for (NsdServiceInfo service : copy) {
            NsdServiceInfo resolved = resolve(nsd, service);
            if (resolved == null || resolved.getHost() == null) { Log.d(TAG, "could not resolve " + service.getServiceName()); continue; }
            String host = resolved.getHost().getHostAddress();
            JSONObject device = deviceInfo(host);
            String model = device.optString("ModelNumber");
            Log.d(TAG, service.getServiceName() + " at " + host + " is " + (model.isEmpty() ? "unknown" : model));
            if (!model.toUpperCase(java.util.Locale.ROOT).startsWith("HW-")) continue;
            String id = device.optString("duid", device.optString("id")).replaceFirst("^uuid:", "");
            if (id.isEmpty()) continue;
            found.add(new Found(id, host, device.optString("name", "Soundbar"), model));
        }
        // Android sometimes sees the announcement but cannot resolve the address, and some networks block
        // announcements altogether: then ask every address on this subnet, and match by device id.
        if (found.isEmpty()) found.addAll(scanSubnet(announced));
        return found;
    }

    /** Soundbars on this /24, found through their device API on port 8001. Prefers ids that were announced. */
    private static List<Found> scanSubnet(java.util.Set<String> announced) {
        List<Found> found = new ArrayList<>();
        String own = LumaLink.localIpv4();
        if (own == null) return found;
        String prefix = own.substring(0, own.lastIndexOf('.') + 1);
        ExecutorService pool = Executors.newFixedThreadPool(32);
        List<java.util.concurrent.Future<Found>> probes = new ArrayList<>();
        for (int i = 1; i < 255; i++) {
            String host = prefix + i;
            if (host.equals(own)) continue;
            probes.add(pool.submit(() -> {
                try (java.net.Socket socket = new java.net.Socket()) {
                    socket.connect(new java.net.InetSocketAddress(host, 8001), 400);
                } catch (Exception closed) {
                    return null;
                }
                JSONObject device = deviceInfo(host);
                String model = device.optString("ModelNumber");
                if (!model.toUpperCase(java.util.Locale.ROOT).startsWith("HW-")) return null;
                String id = device.optString("duid", device.optString("id")).replaceFirst("^uuid:", "");
                return id.isEmpty() ? null : new Found(id, host, device.optString("name", "Soundbar"), model);
            }));
        }
        for (java.util.concurrent.Future<Found> probe : probes) {
            try {
                Found f = probe.get(5, TimeUnit.SECONDS);
                if (f != null) found.add(f);
            } catch (Exception ignored) { }
        }
        pool.shutdownNow();
        found.sort((a, b) -> Boolean.compare(!announced.contains(a.id), !announced.contains(b.id)));
        Log.d(TAG, "subnet scan found " + found.size());
        return found;
    }

    @SuppressWarnings("deprecation")
    private static NsdServiceInfo resolve(NsdManager nsd, NsdServiceInfo service) {
        CountDownLatch done = new CountDownLatch(1);
        NsdServiceInfo[] out = new NsdServiceInfo[1];
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            NsdManager.ServiceInfoCallback callback = new NsdManager.ServiceInfoCallback() {
                @Override public void onServiceInfoCallbackRegistrationFailed(int code) { done.countDown(); }
                @Override public void onServiceUpdated(NsdServiceInfo info) {
                    if (!info.getHostAddresses().isEmpty()) { out[0] = info; done.countDown(); }
                }
                @Override public void onServiceLost() { }
                @Override public void onServiceInfoCallbackUnregistered() { }
            };
            try {
                nsd.registerServiceInfoCallback(service, Runnable::run, callback);
                done.await(3, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            } finally {
                try { nsd.unregisterServiceInfoCallback(callback); } catch (RuntimeException ignored) { }
            }
            if (out[0] != null) {
                for (java.net.InetAddress address : out[0].getHostAddresses())
                    if (address instanceof java.net.Inet4Address) { out[0].setHost(address); break; }
            }
            return out[0];
        }
        try {
            nsd.resolveService(service, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo info, int code) { done.countDown(); }
                @Override public void onServiceResolved(NsdServiceInfo info) { out[0] = info; done.countDown(); }
            });
            done.await(3, TimeUnit.SECONDS);
        } catch (Exception ignored) { }
        return out[0];
    }

    /** The Tizen device API on port 8001: model, name and the stable id. */
    private static JSONObject deviceInfo(String host) {
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL("http://" + host + ":8001/api/v2/").openConnection();
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(3000);
            try (InputStream in = connection.getInputStream()) {
                JSONObject device = new JSONObject(new String(Streams.readAll(in), StandardCharsets.UTF_8)).optJSONObject("device");
                return device == null ? new JSONObject() : device;
            } finally {
                connection.disconnect();
            }
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** Finds soundbars in the background and hands them over on the UI thread. */
    void find(java.util.function.Consumer<List<Found>> done) {
        worker.execute(() -> {
            List<Found> found = discover(4000);
            main.post(() -> done.accept(found));
        });
    }

    private void post(Done done, boolean ok, String message) { main.post(() -> done.done(ok, message)); }

    static JSONArray names(List<Found> found) {
        JSONArray out = new JSONArray();
        for (Found f : found) out.put(f.name + (f.model.isEmpty() ? "" : " (" + f.model + ")"));
        return out;
    }
}
