package com.zaka.nexus.rpc;

import com.zaka.nexus.net.Frame;
import com.zaka.nexus.net.Link;
import com.zaka.nexus.rpc.handlers.Apps;
import com.zaka.nexus.rpc.handlers.CaptureH;
import com.zaka.nexus.rpc.handlers.DeviceH;
import com.zaka.nexus.rpc.handlers.FsH;
import com.zaka.nexus.rpc.handlers.InputH;
import com.zaka.nexus.rpc.handlers.KeylogH;
import com.zaka.nexus.rpc.handlers.LayoutH;
import com.zaka.nexus.rpc.handlers.PermH;
import com.zaka.nexus.rpc.handlers.RadarH;
import com.zaka.nexus.rpc.handlers.ScreenH;
import com.zaka.nexus.rpc.handlers.ShellH;
import com.zaka.nexus.rpc.handlers.SystemH;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Command dispatch.
 *
 * Two lanes:
 *  CTL - single thread, strict ordering (touch stream, nav keys, screen toggles).
 *        Ordering matters: a tap and the swipe that follows must not swap.
 *  IO  - small pool for anything that can take real time (file reads, shell,
 *        package scans). Keeps a slow command from stalling live control.
 */
public final class Router implements Link.Handler {

    public static final int CTL = 0;
    public static final int IO = 1;

    public interface H {
        void handle(Ctx c) throws Exception;

        default int lane() {
            return IO;
        }
    }

    private final Map<String, H> table = new ConcurrentHashMap<>();
    private final Map<String, Ctx> inFlight = new ConcurrentHashMap<>();

    private final ExecutorService ctl = Executors.newSingleThreadExecutor(named("nexus-ctl"));
    private final ExecutorService io = Executors.newFixedThreadPool(6, named("nexus-io"));

    private static ThreadFactory named(String prefix) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    public Router installAll() {
        DeviceH.register(this);
        ScreenH.register(this);
        InputH.register(this);
        FsH.register(this);
        Apps.register(this);
        ShellH.register(this);
        KeylogH.register(this);
        PermH.register(this);
        RadarH.register(this);
        LayoutH.register(this);
        SystemH.register(this);
        CaptureH.register(this);
        U.d("rpc", table.size() + " commands registered");
        return this;
    }

    public void on(String name, int lane, H h) {
        table.put(name, new H() {
            @Override
            public void handle(Ctx c) throws Exception {
                h.handle(c);
            }

            @Override
            public int lane() {
                return lane;
            }
        });
    }

    public void on(String name, H h) {
        table.put(name, h);
    }

    /* ------------------------------------------------------------------ */

    @Override
    public void onFrame(byte[] frame, long generation) {
        Frame.Parsed p = Frame.parse(frame);
        if (p == null) return;

        // Upload chunks arrive on the FILE lane. They are written straight from
        // this reader thread so a later fs.upload.end can never overtake them.
        if (p.type == Frame.FILE) {
            FsH.onBinary(p);
            return;
        }
        if (p.type != Frame.JSON) return; // devices only receive commands

        String json = p.header.isEmpty()
                ? new String(p.body, p.bodyOff, p.bodyLen, java.nio.charset.StandardCharsets.UTF_8)
                : p.header;
        try {
            dispatch(new JSONObject(json));
        } catch (Exception e) {
            U.w("rpc", "bad json: " + e.getMessage());
        }
    }

    public void dispatch(JSONObject msg) {
        String t = msg.optString("t");
        if (!"cmd".equals(t)) {
            if ("ping".equals(t)) {
                try {
                    JSONObject pong = new JSONObject();
                    pong.put("t", "pong");
                    pong.put("ts", msg.optLong("ts", 0));
                    Link.get().sendJson(pong);
                } catch (Exception ignored) {
                }
            }
            return;
        }

        String id = msg.optString("id", "");
        String name = msg.optString("cmd", "");
        JSONObject args = msg.optJSONObject("args");

        H h = table.get(name);
        if (h == null) {
            new Ctx(id, name, args).fail("unknown command: " + name, 404);
            return;
        }

        Ctx c = new Ctx(id, name, args);
        inFlight.put(id, c);
        Runnable task = () -> {
            try {
                h.handle(c);
            } catch (Throwable e) {
                U.w("rpc", name + " failed: " + e);
                c.fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } finally {
                inFlight.remove(id);
            }
        };

        if (h.lane() == CTL) {
            ctl.execute(task);
        } else {
            io.execute(task);
        }
    }

    public void cancel(String id) {
        Ctx c = inFlight.get(id);
        if (c != null) c.cancel();
    }

    @Override
    public void onOpen(long generation) {
        // tell the operator everything that is currently active
        try {
            JSONObject o = new JSONObject();
            o.put("t", "ev");
            o.put("ev", "online");
            o.put("data", DeviceH.snapshot());
            Link.get().sendJson(o);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onClose(String reason, long generation) {
        ScreenH.onLinkLost();
    }

    public void shutdown() {
        ctl.shutdownNow();
        io.shutdownNow();
    }
}
