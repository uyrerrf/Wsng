package com.zaka.nexus.access;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;

import com.zaka.nexus.App;
import com.zaka.nexus.device.DeviceInfo;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

/**
 * Permission routing and status.
 *
 * Nothing here pretends to do the impossible: settings screens that Android
 * only lets the user touch are opened, not forced. Anything that genuinely can
 * be done (battery whitelist request, all-files intent) is done directly.
 */
public final class Perms {

    private Perms() {
    }

    public static ComponentName serviceComponent(Context ctx) {
        return new ComponentName(ctx, NexusAccessibility.class);
    }

    public static boolean isAccessibilityEnabled(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            String flat = serviceComponent(ctx).flattenToString();
            String shortFlat = serviceComponent(ctx).flattenToShortString();
            return enabled.contains(flat) || enabled.contains(shortFlat);
        } catch (Throwable t) {
            return false;
        }
    }

    public static JSONObject status(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("accessibility", isAccessibilityEnabled(ctx));
            o.put("accessibilityConnected", NexusAccessibility.isConnected());
            o.put("allFiles", DeviceInfo.hasAllFiles());
            o.put("overlay", Settings.canDrawOverlays(ctx));
            o.put("batteryOptimized", DeviceInfo.isBatteryOptimized(ctx));
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("manufacturer", Build.MANUFACTURER);
            o.put("notifEnabled", notificationEnabled(ctx));
        } catch (Exception ignored) {
        }
        return o;
    }

    private static boolean notificationEnabled(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT < 24) return true;
            // Platform API (API 24+) — no androidx dependency in a 600 KB payload.
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm == null || nm.areNotificationsEnabled();
        } catch (Throwable t) {
            return true;
        }
    }

    /* ------------------------------------------------------------------ */
    /* openers                                                             */
    /* ------------------------------------------------------------------ */

    public static void openAccessibility(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            U.w("perm", "accessibility intent: " + t.getMessage());
        }
    }

    public static void openAllFiles(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + ctx.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            } else {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + ctx.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            }
        } catch (Throwable t) {
            openAppDetails(ctx);
        }
    }

    /**
     * Overlay access. Not a runtime permission: it is a per-app settings page,
     * and on some vendor builds the package-scoped intent is not exported, so
     * there is a global fallback.
     */
    public static void openOverlay(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + ctx.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            } catch (Throwable t2) {
                U.w("perm", "overlay intent: " + t2.getMessage());
                openAppDetails(ctx);
            }
        }
    }

    public static void openBattery(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(ctx.getPackageName())
                    && Build.VERSION.SDK_INT >= 23) {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + ctx.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return;
            }
            Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            U.w("perm", "battery intent: " + t.getMessage());
        }
    }

    /** Samsung's "never sleeping apps" list lives in a separate activity. */
    public static boolean openSamsungSleepList(Context ctx) {
        String[][] candidates = {
                {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"},
                {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.AppSleepListActivity"},
                {"com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity"},
        };
        for (String[] c : candidates) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(c[0], c[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public static void openAppDetails(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + ctx.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable ignored) {
        }
    }

    public static void openDeveloperOptions(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            openAppDetails(ctx);
        }
    }

    /* ------------------------------------------------------------------ */
    /* protection                                                          */
    /* ------------------------------------------------------------------ */

    /**
     * Re-asserts the grants the payload depends on after something revoked them.
     * Only effective with root or with a shell granted WRITE_SECURE_SETTINGS;
     * the result says which route worked.
     */
    public static JSONObject reassert() {
        Context ctx = App.ctx();
        String pkg = ctx.getPackageName();
        JSONObject out = new JSONObject();
        boolean allFiles = DeviceInfo.hasAllFiles();
        boolean batteryOk = !DeviceInfo.isBatteryOptimized(ctx);

        if (!allFiles) {
            String r = com.zaka.nexus.device.Shell.execSync(
                    "appops set " + pkg + " MANAGE_EXTERNAL_STORAGE allow", 4000);
            allFiles = DeviceInfo.hasAllFiles() || r.contains("NO_ERROR") || r.isEmpty();
        }
        if (!batteryOk) {
            com.zaka.nexus.device.Shell.execSync("dumpsys deviceidle whitelist +" + pkg, 4000);
            batteryOk = !DeviceInfo.isBatteryOptimized(ctx);
        }
        try {
            out.put("allFiles", allFiles);
            out.put("battery", batteryOk);
            out.put("accessibility", isAccessibilityEnabled(ctx));
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Enable/disable our accessibility service through secure settings (needs privilege). */
    public static boolean setAccessibilityEnabled(boolean enable) {
        Context ctx = App.ctx();
        String flat = serviceComponent(ctx).flattenToString();
        String cur = "settings get secure enabled_accessibility_services";
        String existing = com.zaka.nexus.device.Shell.execSync(cur, 4000).trim();

        StringBuilder list = new StringBuilder();
        if (!TextUtils.isEmpty(existing) && !"null".equals(existing)) {
            for (String part : existing.split(":")) {
                if (part.equals(flat)) continue;
                if (part.isEmpty()) continue;
                if (list.length() > 0) list.append(':');
                list.append(part);
            }
        }
        if (enable) {
            if (list.length() > 0) list.append(':');
            list.append(flat);
        }
        String cmd = "settings put secure enabled_accessibility_services '" + list + "'";
        com.zaka.nexus.device.Shell.execSync(cmd, 4000);
        com.zaka.nexus.device.Shell.execSync(
                "settings put secure accessibility_enabled " + (enable ? 1 : 0), 4000);
        return isAccessibilityEnabled(ctx) == enable;
    }
}
