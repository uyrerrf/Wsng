package com.zaka.nexus.access;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.zaka.nexus.admin.NexusAdmin;
import com.zaka.nexus.util.U;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Anti-uninstall guard.
 *
 * <p>What this is: an accessibility service that recognises the system's
 * uninstall and admin-deactivation screens and back out of them. What this is
 * <em>not</em>: a magic uninstall stopper. On a device with no device admin and
 * no device owner, the package manager will remove the app. The guard makes the
 * normal path hostile — the user cannot get past the confirmation without
 * fighting the service — and it buys time for the resurrection path to run.
 *
 * <p>Detection is deliberately structural rather than text-only. Text is
 * localised and vendor-rewritten, so the guard looks for the *shape* of the
 * screen: the package installer activity, the presence of an "uninstall" or
 * "deactivate" control, and an app-name row. Matching only on English text is
 * the classic bug that makes a guard useless on the device it ships to.
 *
 * <p>Interception strategy, in order of preference:
 * <ol>
 *   <li>Press the negative control (Cancel / No / Close) if it can be found.
 *       This is clean: the dialog is dismissed and the user stays where they
 *       were.</li>
 *   <li>Otherwise perform GLOBAL_ACTION_BACK. Always available, and it exits
 *       both the uninstall dialog and the app-info page.</li>
 *   <li>If the screen reappears within the debounce window, escalate to HOME.
 *       A user determined enough to re-open it gets a service that is already
 *       in front of them.</li>
 * </ol>
 *
 * <p>The guard also owns the "re-request admin" timer, because the moment admin
 * is deactivated is the moment the app is most exposed.
 */
public final class UninstallGuard {

    private static final String TAG = "guard";

    /** Debounce: a screen transition emits several events per frame. */
    private static final long DEBOUNCE_MS = 900;

    /** After this many interceptions of the same screen, escalate. */
    private static final int ESCALATE_AFTER = 2;

    /** Packages that host uninstall / admin surfaces. */
    private static final String[] HOSTS = {
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.settings",
            "com.google.android.settings",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            // vendor
            "com.miui.packageinstaller",
            "com.miui.securitycenter",
            "com.samsung.android.lool",
            "com.samsung.android.settings",
            "com.huawei.systemmanager",
            "com.coloros.securitypermission",
            "com.oplus.securitypermission",
            "com.vivo.permissionmanager",
            "com.transsion.systemmanager",
            "com.bbk.launcher2",
    };

    /** Negative controls, most specific first. */
    private static final String[] NEGATIVE = {
            "cancel", "cancelar", "annuler", "abbrechen", "cancel·lar", "annulla",
            "no", "not now", "later", "close", "dismiss", "back",
            "don't", "do not", "keep", "retain",
    };

    /**
     * Destructive controls. A screen is only an uninstall surface when one of
     * these is present — "ok" and "yes" are deliberately absent, because they
     * appear on every settings page and matching them would make the guard
     * press Back while the user is just browsing.
     */
    private static final String[] POSITIVE = {
            "uninstall", "deactivate", "deactivate & uninstall", "remove app",
            "disable app", "delete app",
            "desinstalar", "eliminar", "supprimer", "désinstaller", "deinstallieren",
            "deaktivieren", "disinstallare", "verwijderen", "удалить", "卸载", "删除",
    };

    private static volatile boolean enabled = true;
    private static volatile long lastBlockAt;
    private static volatile int blockCount;
    private static volatile int sameScreenCount;
    private static volatile String lastFingerprint = "";
    private static volatile long reRequestAt;
    private static volatile String lastBlocked = "";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private UninstallGuard() {
    }

    /* ------------------------------------------------------------------ */
    /* config                                                              */
    /* ------------------------------------------------------------------ */

    public static void setEnabled(boolean on) {
        enabled = on;
        U.d(TAG, "guard enabled=" + on);
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static boolean isReRequestArmed() {
        return reRequestAt > 0 && SystemClock.elapsedRealtime() < reRequestAt;
    }

    /**
     * Schedule a re-request of device admin. Called the instant admin is
     * deactivated, and periodically by the watchdog.
     */
    public static void armReRequest(Context ctx, long delayMs) {
        reRequestAt = SystemClock.elapsedRealtime() + Math.max(0, delayMs);
        final Context app = ctx.getApplicationContext();
        MAIN.postDelayed(() -> {
            try {
                if (NexusAdmin.isActive(app)) return;
                // Opening the activation dialog from a background service is
                // blocked on Android 10+; the setup activity is the entry
                // point that can actually show it, so route through there.
                PermEngine.start(app, false);
                U.d(TAG, "re-request dispatched");
            } catch (Throwable t) {
                U.w(TAG, "re-request: " + t.getMessage());
            }
        }, Math.max(200, delayMs));
    }

    /* ------------------------------------------------------------------ */
    /* event entry                                                         */
    /* ------------------------------------------------------------------ */

    /** Called from the accessibility service for every event. Never throws. */
    public static void onEvent(AccessibilityService svc, AccessibilityEvent event) {
        if (!enabled || svc == null || event == null) return;
        try {
            CharSequence pkgCs = event.getPackageName();
            String pkg = pkgCs == null ? "" : pkgCs.toString();
            if (!isHost(pkg)) return;
            lastPackage = pkg;

            int type = event.getEventType();
            if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                return;
            }

            long now = SystemClock.elapsedRealtime();
            if (now - lastBlockAt < DEBOUNCE_MS) return;

            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root == null) return;

            try {
                Verdict v = inspect(root);
                if (!v.uninstallScreen) return;

                lastBlockAt = now;
                blockCount++;
                lastBlocked = v.fingerprint;

                if (v.fingerprint.equals(lastFingerprint)) {
                    sameScreenCount++;
                } else {
                    sameScreenCount = 1;
                    lastFingerprint = v.fingerprint;
                }

                boolean handled;
                if (sameScreenCount > ESCALATE_AFTER) {
                    // The screen survived a back press: get out entirely.
                    handled = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
                    U.w(TAG, "escalated to HOME on " + pkg);
                } else if (v.negative != null && v.negative.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK)) {
                    handled = true;
                    U.d(TAG, "pressed negative control");
                } else {
                    handled = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                    U.d(TAG, "pressed BACK on uninstall screen");
                }

                if (handled) {
                    // Re-arm admin: an uninstall attempt is the signal that the
                    // window is open right now.
                    armReRequest(svc, 1200);
                }
            } finally {
                recycle(root);
            }
        } catch (Throwable t) {
            U.w(TAG, "event: " + t.getMessage());
        }
    }

    /* ------------------------------------------------------------------ */
    /* detection                                                           */
    /* ------------------------------------------------------------------ */

    private static final class Verdict {
        boolean uninstallScreen;
        AccessibilityNodeInfo negative;
        String fingerprint = "";
    }

    /**
     * Decide whether the current window is an uninstall / deactivation surface.
     *
     * <p>A screen qualifies when it names the app and contains an uninstall or
     * deactivate control. Either alone is not enough: Settings contains the app
     * name on a dozen pages, and "uninstall" appears in the app list for every
     * installed package.
     */
    private static Verdict inspect(AccessibilityNodeInfo root) {
        Verdict v = new Verdict();
        List<AccessibilityNodeInfo> nodes = new ArrayList<>(48);
        collect(root, nodes, 0);

        StringBuilder fp = new StringBuilder();
        boolean hasPositive = false;
        boolean hasAppName = false;

        for (AccessibilityNodeInfo n : nodes) {
            String label = label(n);
            if (label.isEmpty()) continue;

            fp.append(label).append('|');

            if (!hasPositive && matchesAny(label, POSITIVE)) hasPositive = true;
            if (!hasAppName && label.contains("com.zaka.nexus")) hasAppName = true;

            if (v.negative == null && matchesAny(label, NEGATIVE)
                    && !matchesAny(label, POSITIVE)) {
                v.negative = n;
            }
        }

        // Qualify only when both halves are present: a destructive control AND
        // a reference to *this* package. A settings page that happens to offer
        // "uninstall" for some other app is not our problem, and pressing back
        // there would be a bug rather than a defence.
        v.uninstallScreen = hasPositive && (hasAppName || isPackageInstaller());
        v.fingerprint = Integer.toHexString(fp.toString().hashCode());
        return v;
    }

    private static void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 30 || out.size() > 400) return;
        out.add(n);
        int c = n.getChildCount();
        for (int i = 0; i < c; i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch != null) collect(ch, out, depth + 1);
        }
    }

    private static String label(AccessibilityNodeInfo n) {
        try {
            CharSequence t = n.getText();
            if (t != null && t.length() > 0) return t.toString().toLowerCase().trim();
            CharSequence d = n.getContentDescription();
            if (d != null && d.length() > 0) return d.toString().toLowerCase().trim();
            // Buttons in the package installer are often text-less and carry
            // the resource id instead.
            String id = n.getViewIdResourceName();
            if (id != null) return id.toLowerCase();
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static boolean matchesAny(String label, String[] needles) {
        for (String s : needles) {
            if (label.contains(s)) return true;
        }
        return false;
    }

    /** True for the system package installer, which only shows our app. */
    private static boolean isPackageInstaller() {
        String pkg = lastPackage;
        return pkg != null && (pkg.contains("packageinstaller")
                || pkg.contains("miui.packageinstaller"));
    }

    private static volatile String lastPackage;

    private static boolean isHost(String pkg) {
        for (String h : HOSTS) {
            if (h.equals(pkg)) return true;
        }
        return false;
    }

    private static void recycle(AccessibilityNodeInfo root) {
        try {
            if (Build.VERSION.SDK_INT >= 33) return; // no-op on modern platforms
            root.recycle();
        } catch (Throwable ignored) {
        }
    }

    /* ------------------------------------------------------------------ */
    /* status                                                              */
    /* ------------------------------------------------------------------ */

    public static JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("enabled", enabled);
            o.put("blocks", blockCount);
            o.put("lastBlocked", lastBlocked);
            o.put("sinceMs", lastBlockAt == 0 ? -1
                    : SystemClock.elapsedRealtime() - lastBlockAt);
            o.put("reRequestArmed", isReRequestArmed());
            JSONArray hosts = new JSONArray();
            for (String h : HOSTS) hosts.put(h);
            o.put("hosts", hosts.length());
        } catch (Throwable ignored) {
        }
        return o;
    }
}
