package com.zaka.nexus.rpc.handlers;

import com.zaka.nexus.apps.AppManager;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;

import org.json.JSONArray;
import org.json.JSONObject;

/** Installed application inventory and control. */
public final class Apps {

    private Apps() {
    }

    public static void register(Router r) {
        r.on("app.list", Router.IO, (Ctx c) -> {
            JSONArray arr = AppManager.list(c.b("system", true), c.b("icons", true), c.i("iconPx", 84));
            JSONObject o = new JSONObject();
            o.put("apps", arr);
            o.put("count", arr.length());
            c.ok(o);
        });

        r.on("app.search", Router.IO, (Ctx c) -> {
            JSONArray arr = AppManager.search(c.str("query", ""));
            JSONObject o = new JSONObject();
            o.put("apps", arr);
            c.ok(o);
        });

        r.on("app.icon", Router.IO, (Ctx c) -> {
            String b64 = AppManager.iconBase64(com.zaka.nexus.App.ctx().getPackageManager(),
                    c.str("pkg"), c.i("px", 128));
            JSONObject o = new JSONObject();
            o.put("pkg", c.str("pkg"));
            o.put("icon", b64 == null ? "" : b64);
            c.ok(o);
        });

        r.on("app.launch", Router.CTL, (Ctx c) -> {
            String res = AppManager.launch(c.str("pkg"));
            c.ok(new JSONObject().put("result", res));
        });

        r.on("app.stop", Router.IO, (Ctx c) -> {
            AppManager.forceStop(c.str("pkg"));
            c.ok(new JSONObject().put("ok", true));
        });

        r.on("app.uninstall", Router.CTL, (Ctx c) -> {
            AppManager.uninstall(c.str("pkg"));
            c.ok(new JSONObject().put("state", "confirmation_requested"));
        });

        r.on("app.detail", Router.IO, (Ctx c) -> c.ok(AppManager.detail(c.str("pkg"))));

        r.on("app.packages", Router.IO, (Ctx c) -> {
            JSONArray arr = new JSONArray();
            for (android.content.pm.PackageInfo pi :
                    com.zaka.nexus.App.ctx().getPackageManager().getInstalledPackages(0)) {
                arr.put(pi.packageName);
            }
            c.ok(new JSONObject().put("packages", arr));
        });
    }
}
