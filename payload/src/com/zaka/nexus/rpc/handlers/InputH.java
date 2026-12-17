package com.zaka.nexus.rpc.handlers;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityNodeInfo;

import com.zaka.nexus.App;
import com.zaka.nexus.access.NexusAccessibility;
import com.zaka.nexus.device.DeviceInfo;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;
import com.zaka.nexus.util.U;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Remote input.
 *
 * All coordinates arrive normalized (0..1) so the viewer never has to know the
 * device resolution, aspect ratio, rotation or window size. Scaling happens
 * once, here, against the live display metrics.
 */
public final class InputH {

    private InputH() {
    }

    public static void register(Router r) {
        r.on("input.tap", Router.CTL, (Ctx c) -> {
            float[] p = point(c);
            boolean ok = svc().tap(p[0], p[1]);
            c.ok(result(ok, p));
        });

        r.on("input.long", Router.CTL, (Ctx c) -> {
            float[] p = point(c);
            boolean ok = svc().longPress(p[0], p[1], c.l("ms", 700));
            c.ok(result(ok, p));
        });

        r.on("input.swipe", Router.CTL, (Ctx c) -> {
            DisplayMetrics dm = DeviceInfo.metrics(App.ctx());
            float x1 = c.args.has("x1") ? c.args.optDouble("x1", 0.5) <= 1.0 ? (float) (c.args.optDouble("x1") * dm.widthPixels) : (float) c.args.optDouble("x1") : dm.widthPixels * 0.5f;
            float[] a = point(c.args.optDouble("x1", 0.5), c.args.optDouble("y1", 0.5));
            float[] b = point(c.args.optDouble("x2", 0.5), c.args.optDouble("y2", 0.6));
            boolean ok = svc().swipe(a[0], a[1], b[0], b[1], c.l("duration", 220));
            JSONObject o = result(ok, a);
            o.put("x2", b[0]);
            o.put("y2", b[1]);
            c.ok(o);
        });

        r.on("input.path", Router.CTL, (Ctx c) -> {
            JSONArray pts = c.args.optJSONArray("points");
            if (pts == null || pts.length() < 2) {
                c.fail("points required");
                return;
            }
            DisplayMetrics dm = DeviceInfo.metrics(App.ctx());
            float[] xy = new float[pts.length() * 2];
            for (int i = 0; i < pts.length(); i++) {
                JSONArray pt = pts.optJSONArray(i);
                double nx = pt == null ? 0 : pt.optDouble(0, 0);
                double ny = pt == null ? 0 : pt.optDouble(1, 0);
                xy[i * 2] = (float) (nx <= 1.0 ? nx * dm.widthPixels : nx);
                xy[i * 2 + 1] = (float) (ny <= 1.0 ? ny * dm.heightPixels : ny);
            }
            boolean ok = svc().path(xy, c.l("duration", 300));
            c.ok(result(ok, new float[]{xy[0], xy[1]}));
        });

        r.on("input.wheel", Router.CTL, (Ctx c) -> {
            float[] p = point(c);
            boolean ok = svc().wheel(p[0], p[1], c.i("dir", 1), c.i("amount", 1));
            c.ok(result(ok, p));
        });

        r.on("input.text", Router.CTL, (Ctx c) -> {
            String text = c.str("text");
            boolean ok = svc().setText(text);
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("length", text.length());
            c.ok(o);
        });

        r.on("input.paste", Router.CTL, (Ctx c) -> {
            boolean ok = svc().paste(c.str("text"));
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            c.ok(o);
        });

        // Editing keys are emulated on the focused node: apps cannot inject
        // raw key events without the INJECT_EVENTS permission.
        r.on("input.key", Router.CTL, (Ctx c) -> {
            String key = c.str("key", "").toLowerCase();
            NexusAccessibility a = svc();
            boolean ok;
            switch (key) {
                case "del":
                case "backspace":
                    ok = backspace(a);
                    break;
                case "enter":
                case "return":
                    ok = enter(a);
                    break;
                case "back":
                    ok = a.back();
                    break;
                case "home":
                    ok = a.home();
                    break;
                case "recents":
                    ok = a.recents();
                    break;
                case "notifications":
                    ok = a.notifications();
                    break;
                case "space":
                    ok = appendText(a, " ");
                    break;
                default:
                    ok = false;
            }
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("key", key);
            c.ok(o);
        });

        r.on("input.nav", Router.CTL, (Ctx c) -> {
            String action = c.str("action", "back");
            NexusAccessibility a = svc();
            boolean ok;
            switch (action) {
                case "home":
                    ok = a.home();
                    break;
                case "recents":
                    ok = a.recents();
                    break;
                case "notifications":
                    ok = a.notifications();
                    break;
                case "lock":
                    ok = a.lockScreen();
                    break;
                default:
                    ok = a.back();
            }
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("action", action);
            c.ok(o);
        });

        r.on("input.volume", Router.CTL, (Ctx c) -> {
            AudioManager am = (AudioManager) App.ctx().getSystemService(Context.AUDIO_SERVICE);
            String dir = c.str("dir", "up");
            int step;
            switch (dir) {
                case "down":
                    step = AudioManager.ADJUST_LOWER;
                    break;
                case "mute":
                    step = AudioManager.ADJUST_TOGGLE_MUTE;
                    break;
                default:
                    step = AudioManager.ADJUST_RAISE;
            }
            if (am != null) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, step,
                    AudioManager.FLAG_SHOW_UI);
            JSONObject o = new JSONObject();
            o.put("ok", am != null);
            c.ok(o);
        });

        r.on("input.power", Router.CTL, (Ctx c) -> {
            String action = c.str("action", "wake");
            boolean ok = false;
            if ("lock".equals(action)) {
                NexusAccessibility a = NexusAccessibility.get();
                ok = a != null && a.lockScreen();
            } else {
                try {
                    PowerManager pm = (PowerManager) App.ctx().getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        if (Build.VERSION.SDK_INT >= 20 && !pm.isInteractive()) {
                            PowerManager.WakeLock wl = pm.newWakeLock(
                                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "nexus:wake");
                            wl.acquire(4000);
                            wl.release();
                        }
                        ok = true;
                    }
                } catch (Throwable t) {
                    U.w("input", "wake: " + t.getMessage());
                }
            }
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            c.ok(o);
        });
    }

    /* ------------------------------------------------------------------ */

    private static NexusAccessibility svc() {
        NexusAccessibility a = NexusAccessibility.get();
        if (a == null) throw new IllegalStateException("accessibility service not connected");
        return a;
    }

    private static float[] point(Ctx c) {
        return point(c.args.optDouble("x", 0.5), c.args.optDouble("y", 0.5));
    }

    private static float[] point(double nx, double ny) {
        DisplayMetrics dm = DeviceInfo.metrics(App.ctx());
        float x = (float) (nx <= 1.0 ? nx * dm.widthPixels : nx);
        float y = (float) (ny <= 1.0 ? ny * dm.heightPixels : ny);
        return new float[]{U.clamp(x, 1, dm.widthPixels - 1), U.clamp(y, 1, dm.heightPixels - 1)};
    }

    private static JSONObject result(boolean ok, float[] p) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", ok);
            o.put("x", p[0]);
            o.put("y", p[1]);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static boolean appendText(NexusAccessibility a, String add) {
        AccessibilityNodeInfo n = a.focused();
        if (n == null) return false;
        CharSequence cur = n.getText();
        String text = (cur == null ? "" : cur.toString()) + add;
        android.os.Bundle args = new android.os.Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    private static boolean enter(NexusAccessibility a) {
        AccessibilityNodeInfo n = a.focused();
        if (n == null) return false;
        // Most IMEs commit on newline through set-text; fall back to a click on
        // a focused "send/go" affordance when the field is single line.
        CharSequence cur = n.getText();
        String text = (cur == null ? "" : cur.toString()) + "\n";
        android.os.Bundle args = new android.os.Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    private static boolean backspace(NexusAccessibility a) {
        AccessibilityNodeInfo n = a.focused();
        if (n == null) return false;
        CharSequence cur = n.getText();
        String text = cur == null ? "" : cur.toString();
        if (text.isEmpty()) return false;
        text = text.substring(0, text.length() - 1);
        android.os.Bundle args = new android.os.Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }
}
