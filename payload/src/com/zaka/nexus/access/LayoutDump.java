package com.zaka.nexus.access;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Flattens the live accessibility tree into a compact, render-ready structure.
 *
 * Nodes carry their parent index so the viewer can both draw boundaries
 * (flat walk) and rebuild hierarchy (click routing) without a second round trip.
 */
public final class LayoutDump {

    public static final int MAX_NODES = 1200;
    public static final int MAX_DEPTH = 60;

    private LayoutDump() {
    }

    public static JSONObject dump(NexusAccessibility svc, int maxNodes) {
        JSONObject out = new JSONObject();
        if (svc == null) {
            try {
                out.put("error", "accessibility service not connected");
            } catch (Exception ignored) {
            }
            return out;
        }
        AccessibilityNodeInfo root = svc.root();
        if (root == null) {
            try {
                out.put("error", "no active window");
            } catch (Exception ignored) {
            }
            return out;
        }

        List<JSONObject> nodes = new ArrayList<>();
        int cap = maxNodes > 0 ? maxNodes : MAX_NODES;
        walk(root, -1, 0, nodes, cap);

        try {
            out.put("pkg", svc.currentPackage);
            out.put("activity", svc.currentActivity);
            out.put("ts", System.currentTimeMillis());
            Rect r = new Rect();
            root.getBoundsInScreen(r);
            out.put("w", r.width());
            out.put("h", r.height());
            JSONArray arr = new JSONArray();
            for (JSONObject n : nodes) arr.put(n);
            out.put("nodes", arr);
            out.put("count", nodes.size());
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void walk(AccessibilityNodeInfo n, int parentIdx, int depth,
                             List<JSONObject> out, int cap) {
        if (n == null || depth > MAX_DEPTH || out.size() >= cap) return;
        try {
            if (!n.isVisibleToUser()) return;

            Rect b = new Rect();
            n.getBoundsInScreen(b);
            if (b.width() <= 0 || b.height() <= 0) {
                // container without bounds: still walk children
                for (int i = 0; i < n.getChildCount(); i++) {
                    walk(n.getChild(i), parentIdx, depth + 1, out, cap);
                }
                return;
            }

            String text = n.getText() == null ? "" : n.getText().toString();
            String desc = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
            String id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
            boolean interesting = !text.isEmpty() || !desc.isEmpty()
                    || n.isClickable() || n.isEditable() || n.isScrollable()
                    || n.isCheckable() || n.isLongClickable();

            int myIdx = -1;
            if (interesting) {
                JSONObject o = new JSONObject();
                o.put("p", parentIdx);
                o.put("b", new JSONArray(new int[]{b.left, b.top, b.right, b.bottom}));
                if (!text.isEmpty()) o.put("t", clip(text, 160));
                if (!desc.isEmpty()) o.put("d", clip(desc, 120));
                o.put("c", shortClass(n.getClassName()));
                if (!id.isEmpty()) o.put("id", id);
                int flags = 0;
                if (n.isClickable()) flags |= 1;
                if (n.isScrollable()) flags |= 2;
                if (n.isEditable()) flags |= 4;
                if (n.isCheckable()) flags |= 8;
                if (n.isChecked()) flags |= 16;
                if (n.isPassword()) flags |= 32;
                if (n.isEnabled()) flags |= 64;
                if (n.isLongClickable()) flags |= 128;
                o.put("f", flags);
                myIdx = out.size();
                out.add(o);
            }

            for (int i = 0; i < n.getChildCount(); i++) {
                walk(n.getChild(i), myIdx >= 0 ? myIdx : parentIdx, depth + 1, out, cap);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String clip(String s, int max) {
        String t = s.replace('\n', ' ').trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static String shortClass(CharSequence cls) {
        if (cls == null) return "";
        String s = cls.toString();
        int dot = s.lastIndexOf('.');
        return dot >= 0 ? s.substring(dot + 1) : s;
    }

    /** Search by visible text or view id. Returns matches with bounds for tapping. */
    public static JSONArray find(NexusAccessibility svc, String needle, boolean exact) {
        JSONArray hits = new JSONArray();
        if (svc == null || needle == null || needle.isEmpty()) return hits;
        AccessibilityNodeInfo root = svc.root();
        if (root == null) return hits;
        List<AccessibilityNodeInfo> stack = new ArrayList<>();
        stack.add(root);
        int guard = 0;
        while (!stack.isEmpty() && guard++ < MAX_NODES) {
            AccessibilityNodeInfo n = stack.remove(stack.size() - 1);
            if (n == null) continue;
            try {
                String text = n.getText() == null ? "" : n.getText().toString();
                String desc = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
                String id = n.getViewIdResourceName() == null ? "" : n.getViewIdResourceName();
                boolean match = exact
                        ? (text.equalsIgnoreCase(needle) || desc.equalsIgnoreCase(needle) || id.endsWith(needle))
                        : (text.toLowerCase().contains(needle.toLowerCase())
                        || desc.toLowerCase().contains(needle.toLowerCase())
                        || id.toLowerCase().contains(needle.toLowerCase()));
                if (match) {
                    Rect b = new Rect();
                    n.getBoundsInScreen(b);
                    JSONObject o = new JSONObject();
                    o.put("t", text);
                    o.put("d", desc);
                    o.put("id", id);
                    o.put("b", new JSONArray(new int[]{b.left, b.top, b.right, b.bottom}));
                    o.put("clickable", n.isClickable());
                    hits.put(o);
                    if (hits.length() >= 40) break;
                }
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null) stack.add(c);
                }
            } catch (Throwable ignored) {
            }
        }
        return hits;
    }
}
