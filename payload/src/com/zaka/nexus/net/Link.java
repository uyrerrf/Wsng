package com.zaka.nexus.net;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.PowerManager;

import com.zaka.nexus.Config;
import com.zaka.nexus.device.DeviceInfo;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Owns the single device<->relay socket and everything about keeping it alive.
 *
 * Survival rules baked in:
 *  - exponential backoff with jitter, capped at 30s, retries forever
 *  - backoff resets only after the relay acknowledges the session ("ready"),
 *    not merely after TCP connects, so a half-broken relay is not treated
 *    as success
 *  - immediate reconnect when the OS reports a usable network
 *  - heartbeat every 20s; 60s without a pong tears the socket down
 *  - one reused partial wake lock with a bounded timeout, renewed by the beat
 *  - generation token: callbacks from a superseded socket are ignored
 */
public final class Link {

    public interface Handler {
        void onFrame(byte[] frame, long generation);

        void onOpen(long generation);

        void onClose(String reason, long generation);
    }

    private static final Link INSTANCE = new Link();

    public static Link get() {
        return INSTANCE;
    }

    private static final int CONNECT_TIMEOUT = 15000;
    private static final int READ_TIMEOUT = 0; // blocking; heartbeat decides
    private static final int BEAT_MS = 20000;
    private static final int DEAD_AFTER_MS = 60000;
    private static final long WAKELOCK_MS = 10 * 60 * 1000L;

    private final Object stateLock = new Object();
    private final AtomicLong generation = new AtomicLong();

    public final AtomicLong rxBytes = new AtomicLong();
    public final AtomicLong txBytes = new AtomicLong();
    public final AtomicLong connects = new AtomicLong();
    public final AtomicLong framesDropped = new AtomicLong();

    private volatile boolean running;
    private volatile Ws ws;
    private volatile long gen;
    private volatile long connectedAt;
    private volatile long lastPongAt;
    private volatile long lastPingAt;
    private volatile boolean sessionReady;
    private volatile long reconnectNow;
    private volatile String lastError = "";
    private volatile int attempt;

    public volatile long rttMs = -1;
    /** Set by the screen pipeline; reported on the dashboard. */
    public volatile double fps;

    private Context ctx;
    private Thread ioThread;
    private Thread beatThread;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback netCallback;
    private volatile Handler handler;

    private Link() {
    }

    public void setHandler(Handler h) {
        this.handler = h;
    }

    /* ------------------------------------------------------------------ */
    /* lifecycle                                                           */
    /* ------------------------------------------------------------------ */

    public synchronized void start(Context context) {
        if (running) return;
        this.ctx = context.getApplicationContext();
        running = true;
        Config.load(ctx);
        registerNetworkCallback();
        acquireWakeLock();
        startIo();
        startBeat();
        U.d("link", "started -> " + Config.url());
    }

    public synchronized void stop() {
        running = false;
        reconnectNow = System.currentTimeMillis();
        Ws w = ws;
        if (w != null) w.close();
        joinQuietly(ioThread);
        joinQuietly(beatThread);
        unregisterNetworkCallback();
        releaseWakeLock();
        U.d("link", "stopped");
    }

    public boolean isRunning() {
        return running;
    }

    public boolean isReady() {
        return running && sessionReady && ws != null && ws.isOpen();
    }

    private static void joinQuietly(Thread t) {
        if (t == null) return;
        try {
            t.join(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /* ------------------------------------------------------------------ */
    /* io loop                                                             */
    /* ------------------------------------------------------------------ */

    private void startIo() {
        if (ioThread != null && ioThread.isAlive()) return;
        ioThread = new Thread(this::ioLoop, "nexus-io");
        ioThread.setDaemon(true);
        ioThread.start();
    }

    private void ioLoop() {
        while (running) {
            long myGen = generation.incrementAndGet();
            gen = myGen;
            Ws active = null;
            try {
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("X-Nexus-Id", DeviceInfo.androidId(ctx));
                headers.put("X-Nexus-Token", Config.token);
                headers.put("X-Nexus-Proto", "1");

                active = Ws.connect(
                        Config.host, Config.port, Config.tls, Config.allowSelfSigned,
                        Config.path + "?id=" + DeviceInfo.androidId(ctx),
                        headers, CONNECT_TIMEOUT, READ_TIMEOUT,
                        new Ws.Sink() {
                            @Override
                            public void onBinary(byte[] data) {
                                rxBytes.addAndGet(data.length);
                                route(data, myGen);
                            }

                            @Override
                            public void onText(String text) {
                                route(U.utf8(text), myGen);
                            }

                            @Override
                            public void onClosed(String reason) {
                                lastError = reason;
                            }
                        });

                ws = active;
                connectedAt = System.currentTimeMillis();
                sessionReady = false;
                lastPongAt = System.currentTimeMillis();
                sendsHello();
                U.d("link", "socket up (gen " + myGen + ")");

                active.readLoop(); // blocks until the socket dies

            } catch (Throwable t) {
                lastError = (t.getMessage() == null) ? t.getClass().getSimpleName() : t.getMessage();
                U.w("link", "connect failed: " + lastError);
            } finally {
                if (active != null) active.close();
                if (ws == active) {
                    ws = null;
                    sessionReady = false;
                }
                notifyClose(lastError, myGen);
            }

            if (!running) break;

            int n = attempt++;
            long delay = backoffMs(n);
            U.d("link", "reconnect in " + delay + "ms (attempt " + (n + 1) + ")");
            if (sleepUnlessInterrupted(delay)) {
                // woken by network change / stop
                attempt = 0;
            }
        }
        U.d("link", "io loop exit");
    }

    /** 2s,4s,8s,16s,30s capped, +/-20% jitter to avoid thundering herds. */
    static long backoffMs(int attempt) {
        long base = 2000L << Math.min(attempt, 4);
        if (base > 30000L) base = 30000L;
        double jitter = 0.8 + (Math.random() * 0.4);
        return (long) (base * jitter);
    }

    /** @return true when interrupted by a network change rather than a plain timeout */
    private boolean sleepUnlessInterrupted(long ms) {
        long end = System.currentTimeMillis() + ms;
        long marker = reconnectNow;
        while (running && System.currentTimeMillis() < end) {
            if (marker != reconnectNow) return true;
            try {
                Thread.sleep(120);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return marker != reconnectNow;
    }

    private void route(byte[] data, long myGen) {
        if (myGen != gen) return; // stale socket
        Ws w = ws;
        Frame.Parsed p = Frame.parse(data);
        if (p == null) {
            // Plain JSON text frame without our binary header.
            try {
                String s = U.utf8(data);
                if (s.startsWith("{") && handleControl(new JSONObject(s))) return;
            } catch (Exception ignored) {
            }
            return;
        }
        if (p.type == Frame.JSON) {
            try {
                String h = p.header.isEmpty()
                        ? new String(p.body, p.bodyOff, p.bodyLen, java.nio.charset.StandardCharsets.UTF_8)
                        : p.header;
                if (handleControl(new JSONObject(h))) return;
            } catch (Exception ignored) {
            }
        }
        Handler h = handler;
        if (h != null) h.onFrame(data, myGen);
    }

    /** @return true when the message was consumed by the link itself */
    private boolean handleControl(JSONObject o) {
        String t = o.optString("t", "");
        if ("pong".equals(t)) {
            long ts = o.optLong("ts", 0);
            if (ts > 0) rttMs = Math.max(0, System.currentTimeMillis() - ts);
            lastPongAt = System.currentTimeMillis();
            return true;
        }
        if ("ready".equals(t)) {
            sessionReady = true;
            attempt = 0;
            lastPongAt = System.currentTimeMillis();
            Handler h = handler;
            if (h != null) h.onOpen(gen);
            return true;
        }
        if ("bye".equals(t)) {
            lastError = o.optString("reason", "server bye");
            Ws w = ws;
            if (w != null) w.close();
            return true;
        }
        return false;
    }

    private void notifyClose(String reason, long myGen) {
        if (myGen != gen) return;
        sessionReady = false;
        Handler h = handler;
        if (h != null) h.onClose(reason, myGen);
    }

    /* ------------------------------------------------------------------ */
    /* outbound                                                            */
    /* ------------------------------------------------------------------ */

    public boolean send(byte[] frame) {
        Ws w = ws;
        if (w == null || !w.isOpen() || !sessionReady) return false;
        long t0 = System.currentTimeMillis();
        boolean ok = w.sendBinary(frame);
        long dt = System.currentTimeMillis() - t0;
        sendLatencyMs = (sendLatencyMs == 0) ? dt : (sendLatencyMs * 3 + dt) / 4;
        if (ok) txBytes.addAndGet(frame.length);
        return ok;
    }

    /** Rolling average of time spent inside send(); used by the screen pipeline. */
    private volatile long sendLatencyMs;

    public long sendLatency() {
        return sendLatencyMs;
    }

    public boolean isCongested() {
        return sendLatencyMs > 300;
    }

    public boolean sendJson(JSONObject o) {
        return send(Frame.pack(Frame.JSON, null, U.utf8(o.toString())));
    }

    private void sendsHello() {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "hello");
            o.put("proto", 1);
            o.put("id", DeviceInfo.androidId(ctx));
            o.put("token", Config.token);
            o.put("meta", DeviceInfo.collect(ctx));
            // Handshake goes out before "ready", so bypass the ready gate.
            Ws w = ws;
            if (w != null) w.sendBinary(Frame.pack(Frame.JSON, null, U.utf8(o.toString())));
        } catch (Exception e) {
            U.w("link", "hello: " + e.getMessage());
        }
    }

    public void sendMeta() {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "meta");
            o.put("meta", DeviceInfo.collect(ctx));
            if (ctx != null) o.getJSONObject("meta").put("fps", fps).put("rtt", rttMs)
                    .put("tx", txBytes.get()).put("rx", rxBytes.get());
            sendJson(o);
        } catch (Exception ignored) {
        }
    }

    /* ------------------------------------------------------------------ */
    /* heartbeat                                                           */
    /* ------------------------------------------------------------------ */

    private void startBeat() {
        if (beatThread != null && beatThread.isAlive()) return;
        beatThread = new Thread(() -> {
            while (running) {
                U.sleepQuietly(5000);
                if (!running) break;
                try {
                    long now = System.currentTimeMillis();
                    Ws w = ws;

                    if (w != null && w.isOpen()) {
                        if (now - lastPingAt >= BEAT_MS) {
                            JSONObject ping = new JSONObject();
                            ping.put("t", "ping");
                            ping.put("ts", now);
                            lastPingAt = now;
                            sendJson(ping);
                        }
                        if (sessionReady && now - lastPongAt > DEAD_AFTER_MS) {
                            U.w("link", "heartbeat lost, recycling socket");
                            lastError = "heartbeat timeout";
                            w.close();
                        }
                        refreshWakeLock();
                    }
                } catch (Throwable t) {
                    U.w("link", "beat: " + t.getMessage());
                }
            }
        }, "nexus-beat");
        beatThread.setDaemon(true);
        beatThread.start();
    }

    /* ------------------------------------------------------------------ */
    /* wake lock                                                           */
    /* ------------------------------------------------------------------ */

    private void acquireWakeLock() {
        try {
            if (wakeLock != null) return;
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nexus:link");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(WAKELOCK_MS);
        } catch (Throwable t) {
            U.w("link", "wakelock: " + t.getMessage());
        }
    }

    private void refreshWakeLock() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(WAKELOCK_MS);
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
        wakeLock = null;
    }

    /* ------------------------------------------------------------------ */
    /* network callbacks                                                   */
    /* ------------------------------------------------------------------ */

    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    if (!running) return;
                    // Wake the backoff sleep and reconnect immediately.
                    reconnectNow = System.currentTimeMillis();
                    attempt = 0;
                    Ws w = ws;
                    if (w == null || !w.isOpen() || !sessionReady) {
                        if (w != null) w.close();
                    }
                }

                @Override
                public void onLost(Network network) {
                    Ws w = ws;
                    if (w != null) w.close();
                }
            };
            cm.registerDefaultNetworkCallback(netCallback);
        } catch (Throwable t) {
            U.w("link", "netcallback: " + t.getMessage());
        }
    }

    private void unregisterNetworkCallback() {
        try {
            if (netCallback != null) {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                cm.unregisterNetworkCallback(netCallback);
            }
        } catch (Throwable ignored) {
        }
        netCallback = null;
    }

    /* ------------------------------------------------------------------ */
    /* diagnostics                                                         */
    /* ------------------------------------------------------------------ */

    public JSONObject stats() {
        JSONObject o = new JSONObject();
        try {
            o.put("ready", isReady());
            o.put("rtt", rttMs);
            o.put("fps", Math.round(fps * 10) / 10.0);
            o.put("tx", txBytes.get());
            o.put("rx", rxBytes.get());
            o.put("connects", connects.get());
            o.put("dropped", framesDropped.get());
            o.put("uptime", connectedAt == 0 ? 0 : (System.currentTimeMillis() - connectedAt));
            o.put("lastError", lastError);
            o.put("endpoint", Config.host + ":" + Config.port);
        } catch (Exception ignored) {
        }
        return o;
    }

    public long connectedAt() {
        return connectedAt;
    }

    public String lastError() {
        return lastError;
    }
}
