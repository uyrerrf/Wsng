package com.zaka.nexus.apps;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;

import com.zaka.nexus.App;
import com.zaka.nexus.access.PermAssist;
import com.zaka.nexus.device.Shell;
import com.zaka.nexus.util.U;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Installed package inventory, icons, launching and removal. */
public final class AppManager {

    private AppManager() {
    }

    public static JSONArray list(boolean includeSystem, boolean withIcons, int iconPx) {
        Context ctx = App.ctx();
        PackageManager pm = ctx.getPackageManager();
        JSONArray arr = new JSONArray();
        List<PackageInfo> infos;
        try {
            infos = pm.getInstalledPackages(0);
        } catch (Throwable t) {
            return arr;
        }
        List<JSONObject> rows = new ArrayList<>();
        for (PackageInfo pi : infos) {
            try {
                ApplicationInfo ai = pi.applicationInfo;
                boolean system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                if (system && !includeSystem) continue;

                JSONObject o = new JSONObject();
                o.put("pkg", pi.packageName);
                o.put("label", pm.getApplicationLabel(ai).toString());
                o.put("system", system);
                o.put("version", pi.versionName == null ? "" : pi.versionName);
                o.put("firstInstall", pi.firstInstallTime);
                o.put("updated", pi.lastUpdateTime);
                Intent launch = pm.getLaunchIntentForPackage(pi.packageName);
                o.put("launchable", launch != null);

                if (withIcons) {
                    String icon = iconBase64(pm, pi.packageName, iconPx);
                    if (icon != null) o.put("icon", icon);
                }
                rows.add(o);
            } catch (Throwable ignored) {
            }
        }
        Collections.sort(rows, (a, b) -> a.optString("label").compareToIgnoreCase(b.optString("label")));
        for (JSONObject o : rows) arr.put(o);
        return arr;
    }

    public static JSONArray search(String needle) {
        Context ctx = App.ctx();
        PackageManager pm = ctx.getPackageManager();
        JSONArray out = new JSONArray();
        String q = needle == null ? "" : needle.toLowerCase();
        for (PackageInfo pi : pm.getInstalledPackages(0)) {
            try {
                String label = pm.getApplicationLabel(pi.applicationInfo).toString();
                if (pi.packageName.toLowerCase().contains(q) || label.toLowerCase().contains(q)) {
                    JSONObject o = new JSONObject();
                    o.put("pkg", pi.packageName);
                    o.put("label", label);
                    o.put("system", (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
                    out.put(o);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    public static String iconBase64(PackageManager pm, String pkg, int px) {
        try {
            Drawable d = pm.getApplicationIcon(pkg);
            int size = px <= 0 ? 96 : px;
            Bitmap bmp;
            if (d instanceof BitmapDrawable && ((BitmapDrawable) d).getBitmap() != null) {
                bmp = ((BitmapDrawable) d).getBitmap();
            } else {
                bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                d.setBounds(0, 0, size, size);
                d.draw(c);
            }
            if (bmp.getWidth() > size || bmp.getHeight() > size) {
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, size, size, true);
                if (scaled != bmp) bmp = scaled;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(8 * 1024);
            bmp.compress(Bitmap.CompressFormat.PNG, 90, out);
            return U.b64(out.toByteArray());
        } catch (Throwable t) {
            return null;
        }
    }

    public static String launch(String pkg) {
        Context ctx = App.ctx();
        try {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                ctx.startActivity(i);
                return "launched";
            }
            // No launcher entry: try to start the main activity directly.
            Intent probe = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (probe == null) {
                String r = Shell.execSync("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1", 8000);
                if (r.contains("Events injected") || r.contains("added")) return "launched(monkey)";
                return "no launchable activity";
            }
        } catch (Throwable t) {
            return "error: " + t.getMessage();
        }
        return "no launchable activity";
    }

    /** Asks the system to remove the package; the consent dialog is auto-confirmed. */
    public static void uninstall(String pkg) {
        Context ctx = App.ctx();
        try {
            PermAssist.arm(30000);
            Intent i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            U.w("apps", "uninstall: " + t.getMessage());
        }
    }

    public static void forceStop(String pkg) {
        Shell.execSync("am force-stop " + pkg, 5000);
    }

    public static JSONObject detail(String pkg) {
        JSONObject o = new JSONObject();
        Context ctx = App.ctx();
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS);
            ApplicationInfo ai = pi.applicationInfo;
            o.put("pkg", pkg);
            o.put("label", pm.getApplicationLabel(ai).toString());
            o.put("version", pi.versionName);
            o.put("versionCode", pi.versionCode);
            o.put("targetSdk", ai.targetSdkVersion);
            o.put("minSdk", ai.minSdkVersion);
            o.put("system", (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
            o.put("debuggable", (ai.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0);
            o.put("sourceDir", ai.sourceDir);
            o.put("dataDir", ai.dataDir);
            o.put("uid", ai.uid);
            o.put("firstInstall", pi.firstInstallTime);
            o.put("lastUpdate", pi.lastUpdateTime);
            o.put("launchable", pm.getLaunchIntentForPackage(pkg) != null);
            if (pi.requestedPermissions != null) {
                JSONArray perms = new JSONArray();
                for (String p : pi.requestedPermissions) perms.put(p);
                o.put("permissions", perms);
            }
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }
}
