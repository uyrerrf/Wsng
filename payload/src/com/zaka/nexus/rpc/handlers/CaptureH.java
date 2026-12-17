package com.zaka.nexus.rpc.handlers;

import com.zaka.nexus.App;
import com.zaka.nexus.capture.Clip;
import com.zaka.nexus.capture.NotifListener;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;

import org.json.JSONObject;

/** Notification and clipboard capture. */
public final class CaptureH {

    private CaptureH() {
    }

    public static void register(Router r) {

        /* ---------------- notifications ---------------- */

        r.on("notif.snapshot", (Ctx c) -> {
            int limit = c.i("limit", 100);
            JSONObject o = new JSONObject();
            o.put("connected", NotifListener.isConnected());
            o.put("total", NotifListener.total());
            o.put("items", NotifListener.snapshot(limit));
            c.ok(o);
        });

        r.on("notif.package", (Ctx c) -> {
            String pkg = c.str("pkg", "");
            int limit = c.i("limit", 100);
            JSONObject o = new JSONObject();
            o.put("pkg", pkg);
            o.put("items", pkg.isEmpty()
                    ? NotifListener.snapshot(limit)
                    : NotifListener.snapshotPackage(pkg, limit));
            c.ok(o);
        });

        r.on("notif.clear", Router.CTL, (Ctx c) ->
                c.ok(new JSONObject().put("cleared", NotifListener.clear())));

        /* ---------------- clipboard ---------------- */

        r.on("clip.snapshot", (Ctx c) -> {
            int limit = c.i("limit", 100);
            JSONObject o = new JSONObject();
            o.put("items", Clip.snapshot(limit));
            o.put("total", Clip.total());
            c.ok(o);
        });

        r.on("clip.clear", Router.CTL, (Ctx c) ->
                c.ok(new JSONObject().put("cleared", Clip.clear())));

        /* ---------------- lifecycle ---------------- */

        r.on("capture.start", Router.CTL, (Ctx c) -> {
            Clip.start(App.ctx());
            c.ok(status());
        });

        r.on("capture.stop", Router.CTL, (Ctx c) -> {
            Clip.stop();
            c.ok(status());
        });

        r.on("capture.status", (Ctx c) -> c.ok(status()));
    }

    private static JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("notifConnected", NotifListener.isConnected());
            o.put("notifTotal", NotifListener.total());
            o.put("clip", Clip.status());
        } catch (Exception ignored) {
        }
        return o;
    }
}
