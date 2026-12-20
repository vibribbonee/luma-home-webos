package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The direct link between this Streamer and a Luma Home LG TV, without Home Assistant (docs/direct-link.md).
 *
 * <p>The LG TV's own control API is the trust anchor: linking runs over the paired and certificate-pinned
 * {@link LgDirect} channel, which hands the TV this Streamer's address and a random secret. The TV signs every
 * request it sends back with that secret ({@link LinkServer}).
 */
final class LumaLink {
    static final int PORT = 47630;
    static final String OVERLAY = "com.spinoff.lumahome.overlay";
    static final String LUMA_APP = "com.spinoff.lumahome";
    static final long MAX_SKEW_S = 60;
    private static final String PREFS = "luma_link";
    private static LumaLink instance;

    private final Context context;
    private final SharedPreferences prefs;

    interface Done { void done(boolean ok, String message); }

    static synchronized LumaLink get(Context context) {
        if (instance == null) instance = new LumaLink(context.getApplicationContext());
        return instance;
    }

    private LumaLink(Context context) {
        this.context = context;
        this.prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    boolean linked() { return prefs.getBoolean("linked", false) && !secret().isEmpty(); }
    /** The TV's HDMI port this Streamer is plugged into (1 or 2). */
    int input() { return prefs.getInt("input", 1); }
    String secret() { return prefs.getString("secret", ""); }
    /** A stable id for this LumaX install; never the MAC or IP. */
    String id() {
        String id = prefs.getString("id", "");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString();
            prefs.edit().putString("id", id).apply();
        }
        return id;
    }
    /** Tap Home opens the launcher (true) or room controls (false); shared with the TV. */
    boolean homeSwap() {
        JSONObject shared = SharedSettings.get(context).values();
        return shared.has("home_swap") ? shared.optBoolean("home_swap", true) : prefs.getBoolean("home_swap", true);
    }
    String tvName() { return prefs.getString("tv_name", "LG TV"); }
    /** The Luma Home version on the TV, as it last reported it over the link; empty when unknown. */
    String tvAppVersion() { return prefs.getString("tv_app_version", ""); }
    void setTvAppVersion(String version) {
        if (version != null && !version.isEmpty() && !version.equals(tvAppVersion()))
            prefs.edit().putString("tv_app_version", version).apply();
    }

    /** Whether the TV accepted the link, as far as we know (it may not have Luma Home installed). */
    boolean tvHasLuma() { return prefs.getBoolean("tv_luma", false); }

    static String deviceName(Context context) {
        String name = null;
        try { name = Settings.Global.getString(context.getContentResolver(), "device_name"); }
        catch (RuntimeException ignored) { }
        if (name == null || name.trim().isEmpty()) name = Build.MODEL;
        return name.trim().length() > 60 ? name.trim().substring(0, 60) : name.trim();
    }

    /**
     * Links with the TV: pairs over the LG API (the TV shows its own prompt the first time), learns which HDMI
     * port this Streamer is on from what the TV shows right now, then hands the TV this Streamer's address and
     * a new secret. Must be started while LumaX is on screen, so the TV shows our input.
     */
    void link(Done done) {
        LgDirect lg = LgDirect.get(context);
        lg.setEnabled(true);
        lg.foregroundApp(app -> {
            int port = hdmiPort(app);
            if (port == 0) {
                done.done(false, app == null
                        ? "LG TV not found. Make sure it's on, then accept the prompt on the TV."
                        : "Switch the TV to the HDMI input of this Streamer, then try again.");
                return;
            }
            String secret = newSecret();
            prefs.edit().putString("secret", secret).putInt("input", port).putBoolean("linked", true).apply();
            lg.query("system/getSystemInfo", new JSONObject(), (info, error) -> {
                if (info != null) {
                    String model = info.optString("modelName");
                    if (!model.isEmpty()) prefs.edit().putString("tv_name", "LG " + model).apply();
                }
                push(done);
            });
        });
    }

    /** Sends the link and the shared preferences to the TV; also used after an address change. */
    void push(Done done) {
        if (!linked()) { done.done(false, "Not linked."); return; }
        String host = localIpv4();
        if (host == null) { done.done(false, "This Streamer has no network address."); return; }
        JSONObject link = LgDirect.json("id", id(), "name", deviceName(context), "host", host, "port", PORT,
                "secret", secret(), "input", input());
        JSONObject settings = LgDirect.json("lumax_enabled", true, "lumax_input", input());
        String soundbar = String.valueOf(SoundbarDirect.get(context).forTv());
        SharedSettings shared = SharedSettings.get(context);
        String sharedSignature = shared.signature();
        configureTv(LgDirect.json("link", link, "settings", settings, "soundbar", SoundbarDirect.get(context).forTv(),
                "shared", shared.forTv()), (ok, message) -> {
            prefs.edit().putBoolean("tv_luma", ok).putString("pushed_host", ok ? host : "")
                    .putString("pushed_soundbar", ok ? soundbar : "")
                    .putString("pushed_shared", ok ? sharedSignature : "").apply();
            done.done(ok, ok ? null : message);
        });
    }

    /** Re-sends the link when this Streamer's address or the soundbar setup changed since the last successful
     *  push (also right after the TV was updated and forgot nothing, but never got the soundbar yet). */
    void refresh() {
        if (!linked()) return;
        String host = localIpv4();
        boolean moved = host != null && !host.equals(prefs.getString("pushed_host", ""));
        boolean soundbar = !String.valueOf(SoundbarDirect.get(context).forTv()).equals(prefs.getString("pushed_soundbar", ""));
        boolean shared = !SharedSettings.get(context).signature().equals(prefs.getString("pushed_shared", ""));
        if (moved || soundbar || shared) push((ok, message) -> { });
    }

    void setHomeSwap(boolean swap) {
        prefs.edit().putBoolean("home_swap", swap).apply();
        SharedSettings.get(context).set(context, "home_swap", swap);
    }

    /** Settings that take effect on the TV straight away (also understood by Luma Home before 0.7.8). */
    private static final java.util.Set<String> TV_RUNTIME = new java.util.HashSet<>(java.util.Arrays.asList(
            "home_swap", "home_button", "input_button_cycle", "microphone", "no_signal", "screensaver",
            "voice_mode", "voice_reply", "voice_listen_seconds", "voice_start_seconds", "voice_silence_seconds"));

    /** A shared setting changed on this Streamer: tell the TV now. If it can't hear us, the next refresh() sends
     *  everything again. */
    void sendShared(JSONObject values, JSONObject times) {
        if (!linked()) return;
        JSONObject runtime = new JSONObject();
        for (java.util.Iterator<String> it = values.keys(); it.hasNext(); ) {
            String key = it.next();
            if (TV_RUNTIME.contains(key)) try { runtime.put(key, values.opt(key)); } catch (org.json.JSONException ignored) { }
        }
        configureTv(LgDirect.json("shared", LgDirect.json("values", values, "times", times), "settings", runtime),
                (ok, m) -> { if (!ok) prefs.edit().putString("pushed_shared", "").apply(); });
    }

    /** The TV just sent these: it has them, so they need not go back. */
    void receivedShared(String signatureBefore) {
        if (prefs.getString("pushed_shared", "").equals(signatureBefore))
            prefs.edit().putString("pushed_shared", SharedSettings.get(context).signature()).apply();
    }


    /** The TV unlinked: forget the secret here (the LG pairing itself stays). */
    void forgetLocally() {
        prefs.edit().remove("secret").remove("linked").remove("pushed_host").remove("tv_luma").apply();
    }

    /** Forgets the link here and asks the TV to forget it too. */
    void unlink(Done done) {
        boolean wasLinked = linked();
        prefs.edit().remove("secret").remove("linked").remove("pushed_host").remove("tv_luma").apply();
        if (!wasLinked) { done.done(true, null); return; }
        configureTv(LgDirect.json("link", JSONObject.NULL, "settings", LgDirect.json("lumax_enabled", false)), done::done);
    }

    /** Applies settings on the TV through the Luma overlay, in the background (it hides itself again). */
    private void configureTv(JSONObject configure, Done done) {
        LgDirect.get(context).request("system.launcher/launch", LgDirect.json("id", OVERLAY,
                "params", LgDirect.json("configure", configure, "background", true)), (ok, message) -> done.done(ok,
                ok ? null : message != null && message.toLowerCase(Locale.ROOT).contains("app")
                        ? "Install Luma Home on the TV to use the LG remote with LumaX." : message));
    }

    static int hdmiPort(String appId) {
        if (appId == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("com\\.webos\\.app\\.hdmi([1-4])").matcher(appId);
        return m.matches() ? Integer.parseInt(m.group(1)) : 0;
    }

    static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return hex(bytes);
    }

    /** The address the TV should use: this device's site-local IPv4 address. */
    static String localIpv4() {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) continue;
                for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) return address.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    // ---- Request signing (shared with the TV's lumax-link.py) ----------------------------------------------

    static String signature(String secret, String time, String nonce, String path, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String message = time + "\n" + nonce + "\n" + path + "\n" + body;
            return hex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Constant-time comparison of a received signature with the expected one. */
    static boolean signatureMatches(String secret, String time, String nonce, String path, String body, String given) {
        if (secret.isEmpty() || given == null) return false;
        byte[] expected = signature(secret, time, nonce, path, body).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, given.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }

    static boolean freshTime(String time, long nowSeconds) {
        try { return Math.abs(nowSeconds - Long.parseLong(time)) <= MAX_SKEW_S; }
        catch (NumberFormatException e) { return false; }
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b));
        return out.toString();
    }

    static JSONObject parse(String text) {
        try { return new JSONObject(text == null || text.isEmpty() ? "{}" : text); }
        catch (JSONException e) { return null; }
    }
}
