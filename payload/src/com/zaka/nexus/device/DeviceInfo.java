package com.zaka.nexus.device;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import com.zaka.nexus.App;
import com.zaka.nexus.access.NexusAccessibility;
import com.zaka.nexus.util.U;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.List;

/** Builds the dashboard payload the operator sees for each device. */
public final class DeviceInfo {

    private DeviceInfo() {
    }

    public static String androidId(Context ctx) {
        try {
            String id = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (id != null && id.length() >= 8) return "d" + id.toLowerCase();
        } catch (Throwable ignored) {
        }
        return "d" + U.hex(U.randomBytes(6)).toLowerCase();
    }

    public static JSONObject collect(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", androidId(ctx));
            o.put("model", Build.MODEL);
            o.put("brand", Build.BRAND);
            o.put("manufacturer", Build.MANUFACTURER);
            o.put("device", Build.DEVICE);
            o.put("product", Build.PRODUCT);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("release", Build.VERSION.RELEASE);
            o.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?");
            o.put("fingerprint", Build.FINGERPRINT);
            o.put("appVersion", version(ctx));
            o.put("uptimeMs", android.os.SystemClock.elapsedRealtime());

            DisplayMetrics dm = metrics(ctx);
            o.put("screenW", dm.widthPixels);
            o.put("screenH", dm.heightPixels);
            o.put("density", dm.densityDpi);

            o.put("battery", batteryPct(ctx));
            o.put("charging", isCharging(ctx));
            o.put("screenOn", isScreenOn(ctx));
            o.put("locked", isLocked(ctx));
            o.put("network", networkType(ctx));
            o.put("ip", localIp());
            o.put("accessibility", NexusAccessibility.isConnected());
            o.put("overlayGranted", Settings.canDrawOverlays(ctx));
            o.put("allFiles", hasAllFiles());
            o.put("batteryOptimized", isBatteryOptimized(ctx));
            o.put("storageFree", storageFree());
            o.put("storageTotal", storageTotal());
            o.put("language", java.util.Locale.getDefault().getLanguage());
            o.put("tz", java.util.TimeZone.getDefault().getID());
        } catch (Exception e) {
            U.w("meta", "collect: " + e.getMessage());
        }
        return o;
    }

    private static String version(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    public static DisplayMetrics metrics(Context ctx) {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        Display d = wm.getDefaultDisplay();
        d.getRealMetrics(dm);
        return dm;
    }

    public static int batteryPct(Context ctx) {
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent it = ctx.registerReceiver(null, f);
            if (it == null) return -1;
            int level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (level < 0 || scale <= 0) return -1;
            return (int) (level * 100f / scale);
        } catch (Throwable t) {
            return -1;
        }
    }

    public static boolean isCharging(Context ctx) {
        try {
            Intent it = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (it == null) return false;
            int s = it.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isScreenOn(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return Build.VERSION.SDK_INT >= 20 ? pm.isInteractive() : pm.isScreenOn();
        } catch (Throwable t) {
            return true;
        }
    }

    public static boolean isLocked(Context ctx) {
        try {
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isBatteryOptimized(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return !pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Throwable t) {
            return true;
        }
    }

    public static boolean hasAllFiles() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return Environment.isExternalStorageManager();
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static String networkType(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.Network n = cm.getActiveNetwork();
            if (n == null) return "offline";
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c == null) return "offline";
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "mobile";
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet";
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return "vpn";
            return "other";
        } catch (Throwable t) {
            return "?";
        }
    }

    /** Best-effort LAN address. Never leaves the dashboard scope. */
    public static String localIp() {
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface ni : ifs) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static long storageFree() {
        try {
            StatFs s = new StatFs(Environment.getDataDirectory().getPath());
            return s.getAvailableBytes();
        } catch (Throwable t) {
            return -1;
        }
    }

    public static long storageTotal() {
        try {
            StatFs s = new StatFs(Environment.getDataDirectory().getPath());
            return s.getTotalBytes();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** True when the package currently has an enabled launcher entry. */
    public static boolean iconVisible(Context ctx) {
        try {
            int state = ctx.getPackageManager()
                    .getComponentEnabledSetting(new android.content.ComponentName(ctx, com.zaka.nexus.ui.MainActivity.class));
            return state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT || state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (Throwable t) {
            return true;
        }
    }

    public static Context ctx() {
        return App.ctx();
    }
}
