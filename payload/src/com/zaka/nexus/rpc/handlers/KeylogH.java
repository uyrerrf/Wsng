package com.zaka.nexus.rpc.handlers;

import com.zaka.nexus.keylog.Keylog;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;

import org.json.JSONObject;

/** Keylogger access. */
public final class KeylogH {

    private KeylogH() {
    }

    public static void register(Router r) {
        r.on("keylog.dump", (Ctx c) -> {
            JSONObject o = new JSONObject();
            o.put("events", Keylog.dump(c.i("limit", Keylog.CAP), c.str("query", ""), c.str("pkg", "")));
            o.put("size", Keylog.size());
            o.put("enabled", Keylog.enabled);
            c.ok(o);
        });

        r.on("keylog.clear", (Ctx c) -> {
            Keylog.clear();
            c.ok(new JSONObject().put("size", Keylog.size()));
        });

        r.on("keylog.enable", (Ctx c) -> {
            Keylog.enabled = c.b("on", true);
            if (!Keylog.enabled) Keylog.clear();
            c.ok(new JSONObject().put("enabled", Keylog.enabled));
        });
    }
}
