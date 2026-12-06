package com.gathin.tvhome;

import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Receives the LG TV's signed requests over the LAN (docs/direct-link.md): Home, room controls and shared
 * preferences. Plain HTTP/1.1, one request per connection, small JSON bodies. A request without a valid
 * signature, with a stale time, or with a nonce seen before is refused before anything runs.
 */
final class LinkServer {
    private static final String TAG = "LumaLink";
    static final int MAX_BODY = 16 * 1024;
    private static final int MAX_HEADERS = 40, MAX_LINE = 4096;
    private static final long NONCE_WINDOW_MS = 2 * 60_000;

    /** Runs on the main thread; returns the JSON reply, or null for "not found". */
    interface Handler { JSONObject handle(String path, JSONObject body) throws Exception; }

    private final LumaLink link;
    private final Handler handler;
    private final android.os.Handler main = new android.os.Handler(Looper.getMainLooper());
    private final Map<String, Long> nonces = new LinkedHashMap<>();
    private final ExecutorService workers = new ThreadPoolExecutor(1, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), new ThreadPoolExecutor.DiscardPolicy());
    private volatile ServerSocket server;
    private Thread acceptor;

    LinkServer(LumaLink link, Handler handler) {
        this.link = link;
        this.handler = handler;
    }

    synchronized void start() {
        if (acceptor != null) return;
        acceptor = new Thread(this::serve, "luma-link");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    synchronized void stop() {
        Thread thread = acceptor;
        acceptor = null;
        ServerSocket socket = server;
        server = null;
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
        if (thread != null) thread.interrupt();
    }

    boolean running() { return acceptor != null; }

    private void serve() {
        long backoff = 1000;
        while (acceptor == Thread.currentThread()) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(LumaLink.PORT), 8);
                server = socket;
                backoff = 1000;
                Log.d(TAG, "Listening for the LG TV on port " + LumaLink.PORT);
                while (acceptor == Thread.currentThread()) {
                    Socket client = socket.accept();
                    workers.execute(() -> handle(client));
                }
            } catch (IOException e) {
                if (acceptor != Thread.currentThread()) return;
                Log.d(TAG, "Link server paused: " + e.getMessage());
                try { Thread.sleep(backoff); } catch (InterruptedException interrupted) { return; }
                backoff = Math.min(backoff * 2, 30_000);
            }
        }
    }

    private void handle(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(3000);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            Request request;
            try {
                request = Request.read(in);
            } catch (IllegalArgumentException bad) {
                respond(out, 400, json("error", bad.getMessage()));
                return;
            }
            if ("OPTIONS".equals(request.method)) { respond(out, 204, null); return; }
            if (!"POST".equals(request.method)) { respond(out, 405, json("error", "Use POST.")); return; }
            String refusal = authorize(request);
            if (refusal != null) {
                Log.d(TAG, "Refused " + request.path + ": " + refusal);
                respond(out, 401, json("error", refusal));
                return;
            }
            JSONObject body = LumaLink.parse(request.body);
            if (body == null) { respond(out, 400, json("error", "The body must be JSON.")); return; }
            JSONObject reply = onMain(request.path, body);
            if (reply == null) respond(out, 404, json("error", "Unknown request."));
            else respond(out, 200, reply);
        } catch (Exception e) {
            Log.d(TAG, "Link request failed: " + e);
        }
    }

    /** Null when the request is genuine; otherwise why it was refused. */
    String authorize(Request request) {
        if (!link.linked()) return "not linked";
        String id = request.header("x-luma-link"), time = request.header("x-luma-time"),
                nonce = request.header("x-luma-nonce"), signature = request.header("x-luma-signature");
        if (!link.id().equals(id)) return "unknown link";
        if (nonce == null || nonce.length() < 16 || nonce.length() > 64) return "bad nonce";
        if (!LumaLink.freshTime(time, System.currentTimeMillis() / 1000)) return "stale request";
        if (!LumaLink.signatureMatches(link.secret(), time, nonce, request.path, request.body, signature))
            return "bad signature";
        synchronized (nonces) {
            long now = System.currentTimeMillis();
            for (Iterator<Map.Entry<String, Long>> it = nonces.entrySet().iterator(); it.hasNext(); ) {
                if (now - it.next().getValue() > NONCE_WINDOW_MS) it.remove();
                else break;
            }
            if (nonces.containsKey(nonce)) return "replayed request";
            if (nonces.size() > 512) return "too many requests";
            nonces.put(nonce, now);
        }
        return null;
    }

    private JSONObject onMain(String path, JSONObject body) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<JSONObject> reply = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        main.post(() -> {
            try { reply.set(handler.handle(path, body)); }
            catch (Exception e) { failure.set(e); }
            finally { done.countDown(); }
        });
        if (!done.await(2500, TimeUnit.MILLISECONDS)) throw new IOException("LumaX is busy.");
        if (failure.get() != null) throw failure.get();
        return reply.get();
    }

    private static void respond(OutputStream out, int status, JSONObject body) throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.toString().getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 204 ? "No Content" : status == 401 ? "Unauthorized"
                : status == 404 ? "Not Found" : status == 405 ? "Method Not Allowed" : "Bad Request";
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Headers: Content-Type, X-Luma-Link, X-Luma-Time, X-Luma-Nonce, X-Luma-Signature\r\n"
                + "Access-Control-Allow-Methods: POST, OPTIONS\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    static JSONObject json(Object... pairs) { return LgDirect.json(pairs); }

    /** One parsed HTTP request; strict limits keep a stray client from tying anything up. */
    static final class Request {
        final String method, path, body;
        private final Map<String, String> headers;

        Request(String method, String path, Map<String, String> headers, String body) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
        }

        String header(String name) { return headers.get(name.toLowerCase(Locale.ROOT)); }

        static Request read(InputStream in) throws IOException {
            String start = line(in);
            String[] parts = start.split(" ");
            if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) throw new IllegalArgumentException("Not HTTP.");
            Map<String, String> headers = new HashMap<>();
            for (int i = 0; ; i++) {
                if (i > MAX_HEADERS) throw new IllegalArgumentException("Too many headers.");
                String header = line(in);
                if (header.isEmpty()) break;
                int colon = header.indexOf(':');
                if (colon <= 0) throw new IllegalArgumentException("Bad header.");
                headers.put(header.substring(0, colon).trim().toLowerCase(Locale.ROOT), header.substring(colon + 1).trim());
            }
            int length = 0;
            String declared = headers.get("content-length");
            if (declared != null) {
                try { length = Integer.parseInt(declared); }
                catch (NumberFormatException e) { throw new IllegalArgumentException("Bad length."); }
            }
            if (length < 0 || length > MAX_BODY) throw new IllegalArgumentException("Body too large.");
            byte[] body = new byte[length];
            int read = 0;
            while (read < length) {
                int n = in.read(body, read, length - read);
                if (n < 0) throw new IOException("Body ended early.");
                read += n;
            }
            String path = parts[1];
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);
            return new Request(parts[0], path, headers, new String(body, StandardCharsets.UTF_8));
        }

        private static String line(InputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int previous = -1;
            while (true) {
                int c = in.read();
                if (c < 0) throw new IOException("Connection closed.");
                if (c == '\n') break;
                if (out.size() >= MAX_LINE) throw new IllegalArgumentException("Line too long.");
                if (previous == '\r') out.write('\r');
                if (c != '\r') out.write(c);
                previous = c;
            }
            return out.toString(StandardCharsets.US_ASCII.name());
        }
    }
}
