package com.zaka.nexus.rpc.handlers;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

import com.zaka.nexus.App;
import com.zaka.nexus.Config;
import com.zaka.nexus.access.NexusAccessibility;
import com.zaka.nexus.access.Perms;
import com.zaka.nexus.device.DeviceInfo;
import com.zaka.nexus.net.Link;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;
import com.zaka.nexus.screen.ScreenSource;

import org.json.JSONObject;

/** Device identity, health and link statistics. */
public final class DeviceH {

    private DeviceH() {
    }

    public static void register(Router r) {
        r.on("device.info", (Ctx c) -> {
            JSONObject meta = DeviceInfo.collect(App.ctx());
            meta.put("link", Link.get().stats());
            meta.put("perms", Perms.status(App.ctx()));
            meta.put("screen", ScreenSource.isRunning() ? ScreenSource.get().status() : new JSONObject());
            c.ok(meta);
        });

        r.on("device.stats", (Ctx c) -> {
            JSONObject o = Link.get().stats();
            o.put("screen", ScreenSource.isRunning() ? ScreenSource.get().status() : new JSONObject());
            c.ok(o);
        });

        r.on("device.ping", (Ctx c) -> {
            JSONObject o = new JSONObject();
            o.put("ts", System.currentTimeMillis());
            o.put("uptime", android.os.SystemClock.elapsedRealtime());
            c.ok(o);
        });

        r.on("device.clipboard.get", (Ctx c) -> {
            JSONObject o = new JSONObject();
            String text;
            NexusAccessibility a = NexusAccessibility.get();
            if (a != null) {
                text = a.clipboardText();
            } else {
                ClipboardManager cm = (ClipboardManager) App.ctx().getSystemService(Context.CLIPBOARD_SERVICE);
                text = (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null)
                        ? String.valueOf(cm.getPrimaryClip().getItemAt(0).coerceToText(App.ctx())) : "";
            }
            o.put("text", text);
            c.ok(o);
        });

        r.on("device.clipboard.set", (Ctx c) -> {
            ClipboardManager cm = (ClipboardManager) App.ctx().getSystemService(Context.CLIPBOARD_SERVICE);
            String text = c.str("text");
            if (cm == null) {
                c.fail("clipboard unavailable");
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText("n", text));
            c.ok();
        });

        r.on("device.config", (Ctx c) -> {
            JSONObject o = new JSONObject();
            o.put("endpoint", Config.url());
            o.put("host", Config.host);
            o.put("port", Config.port);
            o.put("tls", Config.tls);
            c.ok(o);
        });
    }

    /** State pushed right after the relay acknowledges the session. */
    public static JSONObject snapshot() {
        JSONObject o = new JSONObject();
        try {
            o.put("meta", DeviceInfo.collect(App.ctx()));
            o.put("perms", Perms.status(App.ctx()));
            o.put("screen", ScreenSource.isRunning() ? ScreenSource.get().status() : new JSONObject());
            o.put("accessibility", NexusAccessibility.isConnected());
        } catch (Exception ignored) {
        }
        return o;
    }
}
