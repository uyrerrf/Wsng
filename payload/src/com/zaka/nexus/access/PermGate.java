package com.zaka.nexus.access;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;

import com.zaka.nexus.device.DeviceInfo;
import com.zaka.nexus.ui.SetupActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The permission model the payload actually needs, in one place.
 *
 * Two different things live here and they must not be confused:
 *
 *  1. Runtime permissions (dangerous) — only the OS dialog can grant them, and
 *     that dialog can only be raised from an Activity. A background service
 *     calling requestPermissions() throws; that is why the payload ships a real
 *     setup screen instead of hoping.
 *
 *  2. Special accesses (all-files, overlay, battery whitelist, accessibility) —
 *     never granted by a dialog, only by a settings switch the user (or the
 *     accessibility auto-grant window) flips.
 *
 * Every row below is a capability the RPC surface really uses. Nothing is
 * requested "just in case": a permission prompt the user cannot connect to a
 * feature is the fastest way to get the app uninstalled.
 */
public final class PermGate {

    /** Request code for the runtime batch. One code, one result handler. */
    public static final int REQ_RUNTIME = 0x4E20;

    public static final int KIND_RUNTIME = 0;
    public static final int KIND_ALL_FILES = 1;
    public static final int KIND_OVERLAY = 2;
    public static final int KIND_BATTERY = 3;
    public static final int KIND_ACCESSIBILITY = 4;
    /**
     * Device admin. Not a permission — it is a policy grant that the package
     * manager honours by refusing to uninstall without an explicit
     * deactivation, which is what makes the anti-uninstall guard possible.
     */
    public static final int KIND_ADMIN = 5;

    private static final String PREFS = "nexus";
    private static final String K_ASKED = "perm_asked";
    private static final String K_SETUP_DONE = "setup_done";

    private PermGate() {
    }

    /* ------------------------------------------------------------------ */
    /* model                                                               */
    /* ------------------------------------------------------------------ */

    public static final class Row {
        public final String key;
        public final String title;
        public final String detail;
        public final int kind;
        public final String[] runtime;
        /**
         * Essential rows gate the launcher: without them the app cannot do the
         * job at all. The rest are still asked for, but a refusal is not
         * allowed to turn every subsequent launch into a permission screen.
         */
        public final boolean essential;

        Row(String key, String title, String detail, int kind, boolean essential,
            String... runtime) {
            this.key = key;
            this.title = title;
            this.detail = detail;
            this.kind = kind;
            this.essential = essential;
            this.runtime = runtime;
        }
    }

    /** Permissions the app asks the OS for, per API level. */
    public static String[] mediaRuntime() {
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_AUDIO
            };
        }
        if (Build.VERSION.SDK_INT >= 30) {
            return new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE
            };
        }
        return new String[]{
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
        };
    }

    public static List<Row> rows(Context ctx) {
        List<Row> out = new ArrayList<>();
        out.add(new Row("media", "Files & media",
                "Browse, download, upload and preview files on this device.",
                KIND_RUNTIME, true, mediaRuntime()));
        if (Build.VERSION.SDK_INT >= 33) {
            out.add(new Row("notifications", "Notifications",
                    "Background service notice and the remote setup prompt.",
                    KIND_RUNTIME, true, Manifest.permission.POST_NOTIFICATIONS));
        }
        out.add(new Row("allfiles", "All files access",
                "Full filesystem read/write outside the app sandbox.",
                KIND_ALL_FILES, true));
        out.add(new Row("overlay", "Display over other apps",
                "Radar overlay drawn on top of other applications.",
                KIND_OVERLAY, false));
        out.add(new Row("battery", "Battery optimisation off",
                "Keeps the background service alive when the screen sleeps.",
                KIND_BATTERY, false));
        out.add(new Row("accessibility", "Accessibility service",
                "Touch gestures, keylog events and layout inspection.",
                KIND_ACCESSIBILITY, false));
        // Essential: without device admin the package is one tap from removal,
        // and every other capability is lost with it.
        out.add(new Row("admin", "Device administration",
                "Blocks uninstall and keeps remote management alive.",
                KIND_ADMIN, true));
        return out;
    }

    /* ------------------------------------------------------------------ */
    /* state                                                               */
    /* ------------------------------------------------------------------ */

    public static boolean granted(Context ctx, Row r) {
        switch (r.kind) {
            case KIND_RUNTIME:
                return allGranted(ctx, r.runtime);
            case KIND_ALL_FILES:
                return DeviceInfo.hasAllFiles();
            case KIND_OVERLAY:
                return Settings.canDrawOverlays(ctx);
            case KIND_BATTERY:
                return !DeviceInfo.isBatteryOptimized(ctx);
            case KIND_ADMIN:
                return com.zaka.nexus.admin.NexusAdmin.isActive(ctx);
            case KIND_ACCESSIBILITY:
                return Perms.isAccessibilityEnabled(ctx);
            default:
                return false;
        }
    }

    public static boolean allGranted(Context ctx, String[] perms) {
        for (String p : perms) {
            if (!has(ctx, p)) return false;
        }
        return true;
    }

    public static boolean has(Context ctx, String perm) {
        try {
            return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Runtime permissions still missing — the batch handed to requestPermissions(). */
    public static String[] missingRuntime(Context ctx) {
        List<String> miss = new ArrayList<>();
        for (Row r : rows(ctx)) {
            if (r.kind != KIND_RUNTIME) continue;
            for (String p : r.runtime) {
                if (!has(ctx, p)) miss.add(p);
            }
        }
        return miss.toArray(new String[0]);
    }

    /**
     * True once the user has denied a permission and the OS will no longer show
     * the dialog (Android's "don't ask again"). Detected from the framework
     * flag, so no guesswork: shouldShowRequestPermissionRationale() is false
     * both before the first ask and after a permanent denial, and the only
     * thing separating them is that we have asked at least once.
     */
    public static boolean permanentlyDenied(Activity a, String perm) {
        try {
            if (has(a, perm)) return false;
            if (a.shouldShowRequestPermissionRationale(perm)) return false;
            SharedPreferences sp = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return sp.getBoolean(K_ASKED + ":" + perm, false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Record that we raised the dialog, so the permanent-denial test can work. */
    public static void markAsked(Activity a, String[] perms) {
        try {
            SharedPreferences.Editor e =
                    a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
            for (String p : perms) e.putBoolean(K_ASKED + ":" + p, true);
            e.apply();
        } catch (Throwable ignored) {
        }
    }

    public static boolean needsSetup(Context ctx) {
        boolean anyMissing = false;
        boolean essentialMissing = false;
        for (Row r : rows(ctx)) {
            if (granted(ctx, r)) continue;
            anyMissing = true;
            if (r.essential) essentialMissing = true;
        }
        // First run: show everything that is missing. Later launches: only nag
        // about the permissions the app genuinely cannot work without.
        return isSetupDone(ctx) ? essentialMissing : anyMissing;
    }

    public static boolean essentialGranted(Context ctx) {
        for (Row r : rows(ctx)) {
            if (r.essential && !granted(ctx, r)) return false;
        }
        return true;
    }

    public static void setSetupDone(Context ctx, boolean done) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(K_SETUP_DONE, done).apply();
        } catch (Throwable ignored) {
        }
    }

    public static boolean isSetupDone(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(K_SETUP_DONE, false);
        } catch (Throwable t) {
            return false;
        }
    }

    /* ------------------------------------------------------------------ */
    /* reporting                                                           */
    /* ------------------------------------------------------------------ */

    public static JSONObject summary(Context ctx) {
        JSONObject o = new JSONObject();
        JSONArray list = new JSONArray();
        int done = 0;
        try {
            for (Row r : rows(ctx)) {
                boolean ok = granted(ctx, r);
                if (ok) done++;
                JSONObject e = new JSONObject();
                e.put("key", r.key);
                e.put("title", r.title);
                e.put("kind", r.kind);
                e.put("granted", ok);
                if (r.runtime.length > 0) {
                    JSONArray ps = new JSONArray();
                    for (String p : r.runtime) {
                        JSONObject po = new JSONObject();
                        String shortName = p.substring(p.lastIndexOf('.') + 1);
                        po.put("perm", shortName);
                        po.put("granted", has(ctx, p));
                        ps.put(po);
                    }
                    e.put("runtime", ps);
                }
                list.put(e);
            }
            o.put("rows", list);
            o.put("grantedCount", done);
            o.put("total", rows(ctx).size());
            o.put("needsSetup", needsSetup(ctx));
            o.put("essentialGranted", essentialGranted(ctx));
            o.put("setupDone", isSetupDone(ctx));
            o.put("accessibilityConnected", NexusAccessibility.isConnected());
        } catch (Exception ignored) {
        }
        return o;
    }

    /** Called by the setup screen when everything is green. */
    public static void onAllGranted(Context ctx) {
        setSetupDone(ctx, true);
        PermAssist.disarm();
    }

    /** Exposed so the RPC layer can re-open the same UI. */
    public static boolean openSetup(Context ctx, boolean auto) {
        return SetupActivity.prompt(ctx, auto);
    }
}
