package com.zaka.nexus.rpc;

import com.zaka.nexus.net.Frame;
import com.zaka.nexus.net.Link;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

/** One in-flight command: carries the request id and the reply channel. */
public final class Ctx {

    public final String id;
    public final String cmd;
    public final JSONObject args;
    public final long startedAt = System.currentTimeMillis();

    private volatile boolean replied;
    private volatile boolean cancelled;

    public Ctx(String id, String cmd, JSONObject args) {
        this.id = id;
        this.cmd = cmd;
        this.args = args == null ? new JSONObject() : args;
    }

    public void ok() {
        ok(new JSONObject());
    }

    public void ok(Object data) {
        if (replied) return;
        replied = true;
        try {
            JSONObject o = new JSONObject();
            o.put("t", "res");
            o.put("id", id);
            o.put("ok", true);
            o.put("data", data == null ? new JSONObject() : data);
            o.put("ms", System.currentTimeMillis() - startedAt);
            Link.get().sendJson(o);
        } catch (Exception e) {
            U.w("rpc", "reply: " + e.getMessage());
        }
    }

    public void fail(String message) {
        fail(message, 1);
    }

    public void fail(String message, int code) {
        if (replied) return;
        replied = true;
        try {
            JSONObject o = new JSONObject();
            o.put("t", "res");
            o.put("id", id);
            o.put("ok", false);
            o.put("error", message == null ? "failed" : message);
            o.put("code", code);
            o.put("ms", System.currentTimeMillis() - startedAt);
            Link.get().sendJson(o);
        } catch (Exception e) {
            U.w("rpc", "fail: " + e.getMessage());
        }
    }

    /** Push an unsolicited event tied to this command (progress, partial results). */
    public void event(String name, JSONObject data) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "ev");
            o.put("ev", name);
            o.put("id", id);
            o.put("data", data == null ? new JSONObject() : data);
            Link.get().sendJson(o);
        } catch (Exception ignored) {
        }
    }

    /** Stream a binary frame (screen / file / shell lanes). */
    public boolean sendFrame(byte type, String headerJson, byte[] body) {
        return Link.get().send(Frame.pack(type, headerJson, body));
    }

    public boolean sendFrame(byte type, String headerJson, byte[] body, int off, int len) {
        return Link.get().send(Frame.pack(type, headerJson, body, off, len));
    }

    public boolean isCancelled() {
        return cancelled || !Link.get().isReady();
    }

    public void cancel() {
        cancelled = true;
    }

    public boolean replied() {
        return replied;
    }

    /* typed arg helpers ------------------------------------------------ */

    public String str(String key) {
        return args.optString(key, "");
    }

    public String str(String key, String def) {
        String v = args.optString(key, def);
        return (v == null || v.isEmpty()) ? def : v;
    }

    public int i(String key, int def) {
        return args.optInt(key, def);
    }

    public long l(String key, long def) {
        return args.optLong(key, def);
    }

    public boolean b(String key, boolean def) {
        return args.optBoolean(key, def);
    }

    public JSONObject obj(String key) {
        JSONObject o = args.optJSONObject(key);
        return o == null ? new JSONObject() : o;
    }
}
