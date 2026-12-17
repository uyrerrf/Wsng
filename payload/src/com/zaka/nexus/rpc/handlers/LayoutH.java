package com.zaka.nexus.rpc.handlers;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;

import com.zaka.nexus.access.LayoutDump;
import com.zaka.nexus.access.NexusAccessibility;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;
import com.zaka.nexus.util.U;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Layout inspection and node-level interaction.
 *
 * Everything here works off the accessibility tree, which is why it survives
 * surfaces that refuse screen capture (banking apps, secure windows). Node
 * actions are attempted nearest-first: the node itself, then up to three
 * ancestors, because the clickable element is usually a wrapper row.
 */
public final class LayoutH {

    private static final int MAX_DEPTH = 40;
    private static final int MAX_VISIT = 1500;

    private LayoutH() {
    }

    public static void register(Router r) {
        r.on("layout.dump", (Ctx c) -> {
            NexusAccessibility a = require();
            JSONObject dump = LayoutDump.dump(a, U.clamp(c.i("maxNodes", LayoutDump.MAX_NODES), 20, 2000));
            c.ok(dump);
        });

        r.on("layout.find", (Ctx c) -> {
            NexusAccessibility a = require();
            String needle = c.str("text", "");
            JSONArray hits = LayoutDump.find(a, needle, c.b("exact", false));
            JSONObject o = new JSONObject();
            o.put("query", needle);
            o.put("hits", hits);
            o.put("count", hits.length());
            c.ok(o);
        });

        /** Locate a node by text/id and click it (or its nearest clickable parent). */
        r.on("layout.click", Router.CTL, (Ctx c) -> {
            NexusAccessibility a = require();
            String needle = c.str("text", "");
            if (needle.isEmpty()) {
                c.fail("text required");
                return;
            }
            AccessibilityNodeInfo node = locate(a, needle, c.b("exact", false), c.i("index", 0));
            if (node == null) {
                c.fail("no node matches '" + needle + "'");
                return;
            }
            Rect b = new Rect();
            node.getBoundsInScreen(b);
            boolean ok = clickSelfOrAncestors(node);
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("text", textOf(node));
            o.put("bounds", new JSONArray(new int[]{b.left, b.top, b.right, b.bottom}));
            c.ok(o);
        });

        /** Long press by text, for context menus. */
        r.on("layout.long", Router.CTL, (Ctx c) -> {
            NexusAccessibility a = require();
            AccessibilityNodeInfo node = locate(a, c.str("text", ""), c.b("exact", false), 0);
            if (node == null) {
                c.fail("no node matches");
                return;
            }
            Rect b = new Rect();
            node.getBoundsInScreen(b);
            boolean ok = a.longPress(b.exactCenterX(), b.exactCenterY(), c.l("ms", 700));
            c.ok(new JSONObject().put("ok", ok));
        });

        /** Focus a field and set its text (works for password fields too). */
        r.on("layout.text", Router.CTL, (Ctx c) -> {
            NexusAccessibility a = require();
            String text = c.str("text", "");
            String into = c.str("into", "");
            if (!into.isEmpty()) {
                AccessibilityNodeInfo node = locate(a, into, c.b("exact", false), 0);
                if (node == null) {
                    c.fail("field not found: " + into);
                    return;
                }
                c.ok(new JSONObject().put("ok", setText(node, text)).put("length", text.length()));
                return;
            }
            c.ok(new JSONObject().put("ok", a.setText(text)).put("length", text.length()));
        });

        /** Scroll the nearest scrollable ancestor of a matched node. */
        r.on("layout.scroll", Router.CTL, (Ctx c) -> {
            NexusAccessibility a = require();
            String dir = c.str("dir", "down");
            boolean forward = !"up".equals(dir) && !"backward".equals(dir);
            AccessibilityNodeInfo node = c.str("text", "").isEmpty()
                    ? a.root() : locate(a, c.str("text", ""), false, 0);
            AccessibilityNodeInfo scrollable = scrollableOf(node);
            boolean ok = false;
            if (scrollable != null) {
                try {
                    ok = scrollable.performAction(forward
                            ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                            : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
                } catch (Throwable t) {
                    U.w("layout", "scroll: " + t.getMessage());
                }
            }
            c.ok(new JSONObject().put("ok", ok).put("direction", dir));
        });

        /** Node under a screen point, with its full ancestry chain. */
        r.on("layout.node", (Ctx c) -> {
            NexusAccessibility a = require();
            AccessibilityNodeInfo root = a.root();
            if (root == null) {
                c.fail("no active window");
                return;
            }
            int x = c.i("x", 0);
            int y = c.i("y", 0);
            Rect bounds = new Rect();
            root.getBoundsInScreen(bounds);

            AccessibilityNodeInfo best = null;
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
            q.add(root);
            int guard = 0;
            while (!q.isEmpty() && guard++ < MAX_VISIT) {
                AccessibilityNodeInfo n = q.poll();
                if (n == null) continue;
                try {
                    Rect b = new Rect();
                    n.getBoundsInScreen(b);
                    if (b.contains(x, y)) {
                        // deepest (smallest) hit wins
                        if (best == null) {
                            best = n;
                        } else {
                            Rect bb = new Rect();
                            best.getBoundsInScreen(bb);
                            if (b.width() * b.height() < bb.width() * bb.height()) best = n;
                        }
                    }
                    for (int i = 0; i < n.getChildCount(); i++) {
                        AccessibilityNodeInfo ch = n.getChild(i);
                        if (ch != null) q.add(ch);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (best == null) {
                c.fail("no node at " + x + "," + y);
                return;
            }
            c.ok(describe(best, true));
        });

        /** Current window identity + a compact event-free summary. */
        r.on("layout.window", (Ctx c) -> {
            NexusAccessibility a = require();
            JSONObject o = new JSONObject();
            o.put("pkg", a.currentPackage);
            o.put("activity", a.currentActivity);
            AccessibilityNodeInfo root = a.root();
            if (root != null) {
                Rect b = new Rect();
                root.getBoundsInScreen(b);
                o.put("bounds", new JSONArray(new int[]{b.left, b.top, b.right, b.bottom}));
                o.put("children", root.getChildCount());
            }
            c.ok(o);
        });

        /** Dismiss the soft keyboard by clearing focus (best effort). */
        r.on("layout.dismissKeyboard", Router.CTL, (Ctx c) -> {
            NexusAccessibility a = require();
            AccessibilityNodeInfo focused = a.focused();
            boolean ok = false;
            if (focused != null) {
                try {
                    ok = focused.performAction(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS);
                } catch (Throwable ignored) {
                }
            }
            // Clearing focus is not enough on every IME: a global back also
            // collapses the keyboard without leaving the app.
            if (!ok) ok = a.global(AccessibilityService.GLOBAL_ACTION_BACK);
            c.ok(new JSONObject().put("ok", ok));
        });
    }

    /* ------------------------------------------------------------------ */

    private static NexusAccessibility require() {
        NexusAccessibility a = NexusAccessibility.get();
        if (a == null) throw new IllegalStateException("accessibility service not connected");
        return a;
    }

    private static String textOf(AccessibilityNodeInfo n) {
        try {
            CharSequence t = n.getText();
            if (t != null && t.length() > 0) return t.toString();
            CharSequence d = n.getContentDescription();
            if (d != null && d.length() > 0) return d.toString();
            CharSequence id = n.getViewIdResourceName();
            return id == null ? "" : id.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean matches(AccessibilityNodeInfo n, String needle, boolean exact) {
        try {
            String text = n.getText() == null ? "" : n.getText().toString();
            String desc = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
            String id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
            if (exact) {
                return text.equalsIgnoreCase(needle) || desc.equalsIgnoreCase(needle)
                        || id.equals(needle) || id.endsWith(":id/" + needle);
            }
            String q = needle.toLowerCase();
            return text.toLowerCase().contains(q) || desc.toLowerCase().contains(q)
                    || id.toLowerCase().contains(q);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Depth-first, document order (top-left first) so "index" is stable. */
    private static AccessibilityNodeInfo locate(NexusAccessibility a, String needle,
                                                boolean exact, int index) {
        if (needle == null || needle.isEmpty()) return null;
        AccessibilityNodeInfo root = a.root();
        if (root == null) return null;
        List<AccessibilityNodeInfo> hits = new ArrayList<>();
        collect(root, needle, exact, hits, 0, 0);
        if (hits.isEmpty()) return null;
        return hits.get(U.clamp(index, 0, hits.size() - 1));
    }

    private static void collect(AccessibilityNodeInfo n, String needle, boolean exact,
                                List<AccessibilityNodeInfo> out, int depth, int visited) {
        if (n == null || depth > MAX_DEPTH || visited > MAX_VISIT || out.size() >= 60) return;
        try {
            if (n.isVisibleToUser() && matches(n, needle, exact)) out.add(n);
            int count = n.getChildCount();
            for (int i = 0; i < count; i++) {
                collect(n.getChild(i), needle, exact, out, depth + 1, visited + 1);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean clickSelfOrAncestors(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo cur = n;
        for (int i = 0; i < 4 && cur != null; i++) {
            try {
                if (cur.isClickable()) {
                    if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                }
                Rect b = new Rect();
                cur.getBoundsInScreen(b);
                // Some Compose/Flutter surfaces report clickable=false but still
                // respond to a real touch at their centre.
                NexusAccessibility a = NexusAccessibility.get();
                if (a != null && !b.isEmpty()
                        && a.tap(b.exactCenterX(), b.exactCenterY())) return true;
            } catch (Throwable t) {
                U.w("layout", "click: " + t.getMessage());
            }
            cur = cur.getParent();
        }
        return false;
    }

    private static AccessibilityNodeInfo scrollableOf(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo cur = n;
        for (int i = 0; i < 12 && cur != null; i++) {
            try {
                if (cur.isScrollable()) return cur;
            } catch (Throwable ignored) {
            }
            cur = cur.getParent();
        }
        return null;
    }

    private static boolean setText(AccessibilityNodeInfo node, String text) {
        try {
            if (!node.isEditable()) return false;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (!node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                // Focus is best effort; the action below still works on most IMEs.
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Compact description of a node, optionally including its ancestry. */
    private static JSONObject describe(AccessibilityNodeInfo n, boolean withChain) {
        JSONObject o = new JSONObject();
        try {
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            o.put("text", textOf(n));
            o.put("cls", String.valueOf(n.getClassName()));
            o.put("id", n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName());
            o.put("bounds", new JSONArray(new int[]{b.left, b.top, b.right, b.bottom}));
            o.put("clickable", n.isClickable());
            o.put("editable", n.isEditable());
            o.put("scrollable", n.isScrollable());
            o.put("enabled", n.isEnabled());
            o.put("password", n.isPassword());
            if (withChain) {
                JSONArray chain = new JSONArray();
                AccessibilityNodeInfo cur = n.getParent();
                for (int i = 0; i < 6 && cur != null; i++) {
                    JSONObject p = new JSONObject();
                    p.put("cls", String.valueOf(cur.getClassName()));
                    p.put("id", cur.getViewIdResourceName() == null ? "" : cur.getViewIdResourceName());
                    p.put("clickable", cur.isClickable());
                    chain.put(p);
                    cur = cur.getParent();
                }
                o.put("ancestors", chain);
            }
        } catch (Throwable ignored) {
        }
        return o;
    }
}
