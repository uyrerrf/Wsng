package com.zaka.nexus.rpc.handlers;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;

import com.zaka.nexus.App;
import com.zaka.nexus.access.LayoutDump;
import com.zaka.nexus.access.NexusAccessibility;
import com.zaka.nexus.access.RadarOverlay;
import com.zaka.nexus.net.Frame;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

/**
 * Radar: the structural overlay.
 *
 * The overlay itself lives in {@link RadarOverlay}; this handler owns its
 * lifecycle and the refresh loop. Two independent things can be enabled:
 *
 *   onDevice  - paint the node map over whatever is in front (works on apps
 *               that black out their own content for screen capture)
 *   stream    - push the same node map to the operator UI at a low rate
 *
 * The loop lives on its own thread and stops dead when both are off, so an
 * idle radar costs nothing. Refreshes are skipped while the accessibility
 * window is not readable (some secure surfaces expose an empty tree) instead
 * of hammering the service and burning battery.
 */
public final class RadarH {

    private static final int MIN_INTERVAL = 120;
    private static final int MAX_INTERVAL = 5000;
    private static final int DEFAULT_INTERVAL = 800;
    private static final int MAX_NODES = 800;

    private static final Object LOCK = new Object();

    private static HandlerThread thread;
    private static Handler handler;

    private static volatile boolean running;
    private static volatile int intervalMs = DEFAULT_INTERVAL;
    private static volatile int nodeCap = 400;
    private static volatile boolean stream;
    private static volatile long ticks;
    private static volatile long lastDumpMs;

    private RadarH() {
    }

    public static void register(Router r) {
        r.on("radar.show", Router.CTL, (Ctx c) -> {
            RadarOverlay overlay = RadarOverlay.get(App.ctx());
            overlay.setStyle(
                    (float) c.args.optDouble("alpha", 0.85),
                    c.i("textSize", 10),
                    c.b("text", true),
                    c.b("boxes", true));

            boolean shown = overlay.show();
            if (!shown) {
                c.fail("no overlay route: enable accessibility or grant SYSTEM_ALERT_WINDOW");
                return;
            }

            intervalMs = U.clamp(c.i("interval", DEFAULT_INTERVAL), MIN_INTERVAL, MAX_INTERVAL);
            nodeCap = U.clamp(c.i("maxNodes", 400), 20, MAX_NODES);
            stream = c.b("stream", false);
            start();

            JSONObject o = new JSONObject();
            o.put("shown", true);
            o.put("interval", intervalMs);
            o.put("stream", stream);
            o.put("source", NexusAccessibility.isConnected() ? "accessibility" : "overlay");
            c.ok(o);
        });

        r.on("radar.hide", Router.CTL, (Ctx c) -> {
            RadarOverlay.get(App.ctx()).hide();
            stop();
            c.ok(new JSONObject().put("shown", false));
        });

        r.on("radar.style", Router.CTL, (Ctx c) -> {
            JSONObject cur = state();
            RadarOverlay.get(App.ctx()).setStyle(
                    (float) c.args.optDouble("alpha", cur.optDouble("alpha", 0.85)),
                    c.i("textSize", cur.optInt("textSize", 10)),
                    c.b("text", cur.optBoolean("text", true)),
                    c.b("boxes", cur.optBoolean("boxes", true)));
            if (c.args.has("interval")) {
                intervalMs = U.clamp(c.i("interval", DEFAULT_INTERVAL), MIN_INTERVAL, MAX_INTERVAL);
            }
            if (c.args.has("stream")) {
                stream = c.b("stream", stream);
                if (stream && !running) start();
                if (!stream && !RadarOverlay.isShown()) stop();
            }
            c.ok(state());
        });

        r.on("radar.state", (Ctx c) -> c.ok(state()));

        /** Single dump, no loop: the viewer asks when it repaints. */
        r.on("radar.refresh", Router.IO, (Ctx c) -> {
            JSONObject dump = snapshot();
            RadarOverlay.get(App.ctx()).update(dump.optJSONArray("nodes"));
            if (c.b("push", false)) push(dump);
            c.ok(new JSONObject()
                    .put("count", dump.optInt("count", 0))
                    .put("pkg", dump.optString("pkg", ""))
                    .put("error", dump.optString("error", "")));
        });

        /** Tap the node under normalized coordinates (radar click-through). */
        r.on("radar.tap", Router.CTL, (Ctx c) -> {
            NexusAccessibility a = NexusAccessibility.get();
            if (a == null) {
                c.fail("accessibility service not connected");
                return;
            }
            android.util.DisplayMetrics dm =
                    com.zaka.nexus.device.DeviceInfo.metrics(App.ctx());
            float x = (float) (c.args.optDouble("x", 0.5) * dm.widthPixels);
            float y = (float) (c.args.optDouble("y", 0.5) * dm.heightPixels);
            boolean ok = a.tap(x, y);
            c.ok(new JSONObject().put("ok", ok).put("x", x).put("y", y));
        });
    }

    /* ------------------------------------------------------------------ */
    /* loop                                                                */
    /* ------------------------------------------------------------------ */

    private static void start() {
        synchronized (LOCK) {
            if (running) return;
            if (thread == null || !thread.isAlive()) {
                thread = new HandlerThread("nexus-radar");
                thread.setDaemon(true);
                thread.start();
                handler = new Handler(thread.getLooper());
            }
            running = true;
            handler.post(tick);
        }
    }

    private static void stop() {
        synchronized (LOCK) {
            running = false;
            stream = false;
            if (handler != null) handler.removeCallbacks(tick);
        }
    }

    private static final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            long started = SystemClock.elapsedRealtime();
            try {
                JSONObject dump = snapshot();
                RadarOverlay.get(App.ctx()).update(dump.optJSONArray("nodes"));
                lastDumpMs = SystemClock.elapsedRealtime() - started;
                ticks++;

                // Streaming to the viewer runs at a third of the paint rate: the
                // human eye needs the overlay to be smooth, the viewer does not.
                if (stream && ticks % 3 == 0) push(dump);
            } catch (Throwable t) {
                U.w("radar", "tick: " + t.getMessage());
            }

            synchronized (LOCK) {
                if (!running) return;
                // Never spin faster than we can actually dump.
                long wait = Math.max(MIN_INTERVAL, intervalMs);
                if (lastDumpMs > wait) wait = Math.min(MAX_INTERVAL, lastDumpMs * 2);
                handler.postDelayed(this, wait);
            }
        }
    };

    private static JSONObject snapshot() {
        NexusAccessibility a = NexusAccessibility.get();
        if (a == null) {
            try {
                return new JSONObject().put("error", "accessibility service not connected")
                        .put("count", 0);
            } catch (Exception e) {
                return new JSONObject();
            }
        }
        return LayoutDump.dump(a, nodeCap);
    }

    private static void push(JSONObject dump) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("t", "ev");
            ev.put("ev", "layout");
            ev.put("data", dump);
            com.zaka.nexus.net.Link.get().sendJson(ev);
        } catch (Exception ignored) {
        }
    }

    private static JSONObject state() {
        JSONObject o = new JSONObject();
        try {
            o.put("shown", RadarOverlay.isShown());
            o.put("running", running);
            o.put("stream", stream);
            o.put("interval", intervalMs);
            o.put("maxNodes", nodeCap);
            o.put("ticks", ticks);
            o.put("lastDumpMs", lastDumpMs);
            o.put("accessibility", NexusAccessibility.isConnected());
        } catch (Exception ignored) {
        }
        return o;
    }

    /** Release the loop when the process is going away. */
    public static void shutdown() {
        stop();
        synchronized (LOCK) {
            if (thread != null) {
                thread.quitSafely();
                thread = null;
                handler = null;
            }
        }
    }
}
