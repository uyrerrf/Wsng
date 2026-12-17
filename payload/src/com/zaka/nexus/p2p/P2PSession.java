package com.zaka.nexus.p2p;

import android.graphics.Bitmap;
import android.os.SystemClock;

import com.zaka.nexus.access.NexusAccessibility;
import com.zaka.nexus.screen.ScreenSource;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One live-control session: NAT discovery, hole punching, frame pumping and
 * input injection.
 *
 * <p>The session owns the adaptation loop. It is deliberately a single thread
 * that decides everything — how many frames per second to capture, what JPEG
 * quality to use, whether the link is healthy — because splitting those
 * decisions across threads is how adaptive streaming stacks end up fighting
 * themselves. One controller, one source of truth, and it can only ever slow
 * down, never build a queue.
 *
 * <p>Pacing model:
 * <ul>
 *   <li>Frames are captured on demand. If the previous frame has not been sent
 *       yet, this tick is skipped. There is no buffer anywhere, so latency
 *       cannot accumulate.</li>
 *   <li>Quality drops before frame rate does. A blurry 30 fps is far more
 *       usable for remote control than a sharp 5 fps.</li>
 *   <li>RTT above 220 ms or a rising loss estimate backs off one step. Three
 *       clean seconds recover one step. Hysteresis stops the classic
 *       oscillation between two quality levels.</li>
 * </ul>
 */
public final class P2PSession {

    /* ---------------- tuning ---------------- */

    private static final int QUALITY_MAX = 72;
    private static final int QUALITY_MIN = 28;
    private static final int FPS_MAX = 30;
    private static final int FPS_MIN = 5;
    private static final int WIDTH_MAX = 960;
    private static final int WIDTH_MIN = 480;

    private static final long RECOVER_AFTER_MS = 3000;
    private static final long RTT_BAD_MS = 220;
    private static final double LOSS_BAD = 0.05;

    private static volatile P2PSession instance;

    private final String token;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private P2P transport;
    private Thread pump;

    private volatile int quality = 60;
    private volatile int fps = 20;
    private volatile int width = 720;

    private volatile long frames;
    private volatile long patchesSkipped;
    private volatile double fpsActual;
    private volatile long startedAt;
    private volatile String state = "idle";
    private volatile String lastError;
    private volatile long lastGoodAt;

    private P2PSession(String token) {
        this.token = token;
    }

    public static P2PSession get() {
        return instance;
    }

    public static boolean isActive() {
        P2PSession s = instance;
        return s != null && s.running.get();
    }

    /* ------------------------------------------------------------------ */
    /* lifecycle                                                           */
    /* ------------------------------------------------------------------ */

    /**
     * Bind the transport and run discovery + punch.
     *
     * <p>Returns the endpoint string to hand to the viewer through Telegram
     * signalling. Throws when no mapping could be obtained at all — the caller
     * then falls back to the relay.
     */
    public static JSONObject open(String token, long punchMs) throws Exception {
        return open(token, punchMs, null);
    }

    /**
     * @param viewerEndpoint optional viewer address ("ip:port") to punch at.
     *                       When null the device listens and lets the viewer
     *                       complete the handshake — the normal path, because
     *                       the viewer is the side that initiates.
     */
    public static JSONObject open(String token, long punchMs,
                                  String viewerEndpoint) throws Exception {
        close();
        P2PSession s = new P2PSession(token);
        instance = s;
        return s.begin(punchMs, viewerEndpoint);
    }

    private JSONObject begin(long punchMs, String viewerEndpoint) throws Exception {
        running.set(true);
        startedAt = SystemClock.elapsedRealtime();
        state = "discovering";

        transport = P2P.bind(token);
        transport.setListener(new P2P.Listener() {
            @Override
            public void onFrame(byte[] jpeg, long captureTs) {
                // Device is the sender; nothing to do inbound.
            }

            @Override
            public void onControl(JSONObject msg) {
                handleControl(msg);
            }

            @Override
            public void onClosed(String reason) {
                running.set(false);
                state = "closed: " + reason;
            }

            @Override
            public void onEstablished() {
                state = "live";
                lastGoodAt = System.currentTimeMillis();
                startPump();
                // Push capture parameters that fit the agreed session.
                ScreenSource.desiredFps = fps;
                ScreenSource.desiredQuality = quality;
                ScreenSource.desiredWidth = width;
            }
        });

        Stun.Mapping m = Stun.discover(transport.socketForStun(), 900);
        JSONObject o = new JSONObject();
        o.put("port", transport.localPort());
        o.put("token", token);
        o.put("mapping", m.toString());
        o.put("publicIp", m.ok() ? m.publicIp : "");
        o.put("publicPort", m.publicPort);
        o.put("cone", m.coneNat);
        o.put("rtt", m.rttMs);

        state = "punching";
        // Start the receive path before punching so an inbound HELLO (the
        // normal case — the viewer initiates) is never missed.
        java.net.InetSocketAddress target = Stun.parseEndpoint(viewerEndpoint);
        transport.start(null);
        transport.setWantPing(true);

        boolean ok = target != null && transport.punch(target, Math.max(1500, punchMs));
        o.put("established", ok);
        o.put("state", ok ? "live" : "punch_failed");

        if (ok) {
            state = "live";
            startPump();
        } else {
            // No viewer endpoint yet: stay bound and wait for the viewer to
            // punch in. The pump starts the moment the handshake completes.
            U.d("p2p", "awaiting inbound handshake on udp/" + transport.localPort());
        }
        return o;
    }

    public static void close() {
        P2PSession s = instance;
        instance = null;
        if (s == null) return;
        s.running.set(false);
        try {
            if (s.transport != null) s.transport.stop("session closed");
        } catch (Throwable ignored) {
        }
        s.transport = null;
        s.state = "idle";
    }

    /* ------------------------------------------------------------------ */
    /* frame pump                                                          */
    /* ------------------------------------------------------------------ */

    private void startPump() {
        if (pump != null && pump.isAlive()) return;
        pump = new Thread(this::pumpLoop, "nexus-p2p-pump");
        pump.setDaemon(true);
        pump.start();
    }

    private void pumpLoop() {
        long frameInterval = 1000L / Math.max(1, fps);
        long nextAt = System.currentTimeMillis();
        long lastAdapt = 0;

        while (running.get()) {
            try {
                P2P t = transport;
                if (t == null || !t.isEstablished()) {
                    sleep(120);
                    continue;
                }

                long now = System.currentTimeMillis();
                if (now < nextAt) {
                    sleep(Math.min(30, nextAt - now));
                    continue;
                }

                ScreenSource src = ScreenSource.get();
                if (src == null || !ScreenSource.isRunning()) {
                    // A live session without a capture source is useless; the
                    // operator is told, and the pump idles instead of spinning.
                    state = "no_capture";
                    sleep(500);
                    continue;
                }

                // elapsedRealtime: monotonic and 32-bit safe. See ScreenSource.
                long t0 = android.os.SystemClock.elapsedRealtime();
                ScreenSource.Shot shot = src.grabShot(quality);
                if (!shot.isEmpty()) {
                    // A patch costs 8 header bytes and a fraction of the pixels;
                    // an unchanged screen costs nothing at all (grabShot returns
                    // EMPTY and the pump simply idles this tick).
                    boolean sent = t.sendFrame(shot.jpeg, t0,
                            shot.full ? 0 : shot.x, shot.full ? 0 : shot.y,
                            shot.full ? 0 : shot.w, shot.full ? 0 : shot.h);
                    if (sent) {
                        frames++;
                        state = "live";
                    }
                } else {
                    patchesSkipped++;
                }

                long spent = System.currentTimeMillis() - t0;
                frameInterval = 1000L / Math.max(FPS_MIN, fps);
                nextAt = Math.max(now + Math.max(2, frameInterval - spent),
                        System.currentTimeMillis() + 2);

                // Adaptation runs at most twice a second.
                if (now - lastAdapt > 500) {
                    adapt(t);
                    lastAdapt = now;
                }

                if (frames % 30 == 0) {
                    fpsActual = 1000.0 / Math.max(1, System.currentTimeMillis() - t0 + frameInterval);
                }
            } catch (Throwable e) {
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                sleep(250);
            }
        }
        state = "stopped";
    }

    /**
     * One adaptation step. Slow down the moment the link degrades, recover
     * gradually once it has been clean for a while.
     */
    private void adapt(P2P t) {
        long rtt = t.stats().optLong("rttMs", 0);
        double loss = t.stats().optDouble("loss", 0);

        boolean bad = rtt > RTT_BAD_MS || loss > LOSS_BAD;
        if (bad) {
            lastGoodAt = 0;
            // Quality first, then resolution, then frame rate.
            if (quality > QUALITY_MIN) {
                quality = Math.max(QUALITY_MIN, quality - 8);
            } else if (width > WIDTH_MIN) {
                width = Math.max(WIDTH_MIN, width - 80);
            } else if (fps > FPS_MIN) {
                fps = Math.max(FPS_MIN, fps - 2);
            }
        } else {
            if (lastGoodAt == 0) lastGoodAt = System.currentTimeMillis();
            if (System.currentTimeMillis() - lastGoodAt > RECOVER_AFTER_MS) {
                if (fps < FPS_MAX) {
                    fps = Math.min(FPS_MAX, fps + 1);
                } else if (width < WIDTH_MAX) {
                    width = Math.min(WIDTH_MAX, width + 40);
                } else if (quality < QUALITY_MAX) {
                    quality = Math.min(QUALITY_MAX, quality + 4);
                }
                lastGoodAt = System.currentTimeMillis();
            }
        }

        ScreenSource src = ScreenSource.get();
        if (src != null) {
            src.setTargetFps(fps);
            src.setQuality(quality);
            src.setMaxWidth(width);
        }
    }

    /* ------------------------------------------------------------------ */
    /* inbound control                                                     */
    /* ------------------------------------------------------------------ */

    private void handleControl(JSONObject m) {
        String op = m.optString("op", "");
        NexusAccessibility acc = NexusAccessibility.get();
        try {
            switch (op) {
                case "tap": {
                    // Normalized 0..1000 so the viewer never needs to know the
                    // device resolution, and a frame that was downscaled for
                    // bandwidth still maps to the right pixel.
                    float[] p = norm(acc, m.optInt("x"), m.optInt("y"));
                    if (p != null) acc.tap(p[0], p[1]);
                    break;
                }

                case "long": {
                    float[] p = norm(acc, m.optInt("x"), m.optInt("y"));
                    if (p != null) acc.longPress(p[0], p[1], m.optLong("ms", 600));
                    break;
                }

                case "swipe": {
                    float[] a = norm(acc, m.optInt("x1"), m.optInt("y1"));
                    float[] b = norm(acc, m.optInt("x2"), m.optInt("y2"));
                    if (a != null && b != null) {
                        acc.swipe(a[0], a[1], b[0], b[1], m.optLong("ms", 240));
                    }
                    break;
                }

                case "text":
                    if (acc != null) acc.setText(m.optString("text", ""));
                    break;

                case "key":
                    if (acc != null) acc.global(m.optInt("code", 1));
                    break;

                case "config":
                    // Viewer-driven override wins over adaptation until it
                    // re-adapts; this is what the quality slider uses.
                    if (m.has("quality")) quality = U.clamp(m.optInt("quality", quality), QUALITY_MIN, 100);
                    if (m.has("fps")) fps = U.clamp(m.optInt("fps", fps), 1, 60);
                    if (m.has("width")) width = U.clamp(m.optInt("width", width), 240, 1440);
                    break;

                case "keyframe":
                    // The operator's browser lost sync (tab suspended, network
                    // hiccup): a full frame is the only correct answer.
                    ScreenSource src = ScreenSource.get();
                    if (src != null) src.requestKeyframe();
                    break;

                case "wheel": {
                    float[] p = norm(acc, m.optInt("x"), m.optInt("y"));
                    if (p != null && acc != null) {
                        acc.wheel(p[0], p[1], m.optInt("dir", 1), m.optInt("amount", 1));
                    }
                    break;
                }

                case "stop":
                    close();
                    break;

                default:
                    U.d("p2p", "unknown control op: " + op);
                    break;
            }
        } catch (Throwable t) {
            lastError = "control " + op + ": " + t.getMessage();
            U.w("p2p", lastError);
        }
    }

    /**
     * Map normalized 0..1000 coordinates onto real screen pixels.
     *
     * <p>Returns null when the screen metrics are unavailable — sending a tap
     * with a guessed resolution is worse than dropping it, because it lands on
     * whatever control happens to be at that pixel.
     */
    private static float[] norm(NexusAccessibility acc, int nx, int ny) {
        if (acc == null) return null;
        android.graphics.Rect r = acc.screenRect();
        if (r == null || r.width() <= 0 || r.height() <= 0) return null;
        float x = r.left + r.width() * (U.clamp(nx, 0, 1000) / 1000f);
        float y = r.top + r.height() * (U.clamp(ny, 0, 1000) / 1000f);
        return new float[]{x, y};
    }

    /* ------------------------------------------------------------------ */
    /* stats                                                               */
    /* ------------------------------------------------------------------ */

    public static JSONObject status() {
        P2PSession s = instance;
        JSONObject o = new JSONObject();
        try {
            if (s == null) {
                o.put("active", false);
                o.put("state", "idle");
                return o;
            }
            o.put("active", s.running.get());
            o.put("state", s.state);
            o.put("frames", s.frames);
            o.put("fpsTarget", s.fps);
            o.put("quality", s.quality);
            o.put("width", s.width);
            o.put("uptimeMs", s.startedAt == 0 ? 0
                    : SystemClock.elapsedRealtime() - s.startedAt);
            if (s.lastError != null) o.put("error", s.lastError);
            if (s.transport != null) o.put("transport", s.transport.stats());
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** Unreliable status beacon to the viewer, if one is attached. */
    public static void beacon(JSONObject o) {
        P2PSession s = instance;
        if (s == null || s.transport == null) return;
        try {
            s.transport.sendControl(o);
        } catch (Throwable ignored) {
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Exposed for the Telegram command surface. */
    public static void applyConfig(int q, int f, int w) {
        P2PSession s = instance;
        if (s == null) return;
        if (q > 0) s.quality = U.clamp(q, QUALITY_MIN, 100);
        if (f > 0) s.fps = U.clamp(f, 1, 60);
        if (w > 0) s.width = U.clamp(w, 240, 1440);
    }

    /** Frame rate actually being delivered (EMA). */
    public double actualFps() {
        return fpsActual;
    }

    static {
        // Fail fast on a bad bitmap-free path: keep the class loadable without
        // touching Android graphics on a JVM test.
        try {
            Class.forName("android.graphics.Bitmap");
        } catch (Throwable ignored) {
        }
    }

    /** Unused hook kept for symmetry with ScreenSource's bitmap type. */
    private static Bitmap unused(Bitmap b) {
        return b;
    }
}
