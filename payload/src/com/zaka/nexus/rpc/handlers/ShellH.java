package com.zaka.nexus.rpc.handlers;

import com.zaka.nexus.device.Shell;
import com.zaka.nexus.net.Frame;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

import java.util.UUID;

/** Remote shell with live output streaming. */
public final class ShellH {

    private ShellH() {
    }

    public static void register(Router r) {
        r.on("shell.exec", Router.IO, (Ctx c) -> {
            String cmd = c.str("cmd", "");
            if (cmd.isEmpty()) {
                c.fail("cmd required");
                return;
            }
            final String xid = UUID.randomUUID().toString();
            final long timeout = c.l("timeout", 60000);

            JSONObject start = new JSONObject();
            start.put("t", "ev");
            start.put("ev", "shell.start");
            start.put("id", c.id);
            JSONObject sd = new JSONObject();
            sd.put("xid", xid);
            sd.put("cmd", cmd);
            start.put("data", sd);
            com.zaka.nexus.net.Link.get().sendJson(start);

            final long deadline = System.currentTimeMillis() + Math.max(2000, timeout);

            int code = Shell.execStreaming(cmd, new Shell.Sink() {
                @Override
                public void chunk(String channel, byte[] data, int len) {
                    JSONObject h = new JSONObject();
                    try {
                        h.put("xid", xid);
                        h.put("ch", channel);
                    } catch (Exception ignored) {
                    }
                    c.sendFrame(Frame.SHELL, h.toString(), data, 0, len);
                }

                @Override
                public boolean alive() {
                    return !c.isCancelled() && System.currentTimeMillis() < deadline;
                }
            });

            JSONObject o = new JSONObject();
            o.put("xid", xid);
            o.put("code", code);
            o.put("timedOut", System.currentTimeMillis() >= deadline);
            c.ok(o);
        });

        r.on("shell.quick", Router.IO, (Ctx c) -> {
            Shell.Result res = Shell.exec(c.str("cmd", "id"), (int) c.l("timeout", 8000), null, 256 * 1024);
            JSONObject o = new JSONObject();
            o.put("code", res.code);
            o.put("out", res.out);
            o.put("err", res.err);
            o.put("timedOut", res.timedOut);
            c.ok(o);
        });

        r.on("shell.root", Router.IO, (Ctx c) -> {
            JSONObject o = new JSONObject();
            o.put("root", Shell.hasRoot());
            o.put("uid", Shell.execSync("id", 3000).trim());
            c.ok(o);
        });

        r.on("shell.cancel", Router.CTL, (Ctx c) -> {
            String target = c.str("id", "");
            if (!target.isEmpty()) c.cancel();
            c.ok(new JSONObject().put("cancelled", target));
        });
    }
}
