package com.zaka.nexus.access;

import android.os.SystemClock;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.zaka.nexus.util.PermText;
import com.zaka.nexus.util.U;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Autonomous permission-dialog driver.
 *
 * This is the component that makes "grant everything by itself" real: whenever
 * a system permission surface comes up, it finds the most permissive control on
 * it and presses it. It is event driven, so it reacts the frame the dialog
 * appears instead of polling on a timer.
 *
 * Rules, each of which exists because the naive version breaks on real devices:
 *
 *  1. Never click a denial. "Don't allow" contains "allow", so plain substring
 *     matching will happily accept a refusal. Negatives are tested first and a
 *     node matching both is thrown away outright.
 *
 *  2. Prefer the most permissive option on offer:
 *     allow-all-the-time > while-using > only-this-time > allow.
 *
 *  3. Resource IDs beat text. Dialog labels are localised (and on MIUI, EMUI
 *     and OneUI they are *rewritten*), but resource IDs are stable, and
 *     flagReportViewIds is enabled in the service config.
 *
 *  4. Never press the same control twice inside {@link #DEBOUNCE_MS}. A dialog
 *     animation emits several events per frame; without the debounce this
 *     double-taps and lands on whatever replaces the button.
 *
 *  5. Toggles are switches, not buttons. All-files and battery screens use
 *     android.widget.Switch, so state is checked first — switching a granted
 *     permission back off is worse than doing nothing.
 *
 *  6. Some permission lists scroll. A miss triggers one scroll-forward before
 *     the engine is told "not here".
 */
public final class PermAssist {

    /* ------------------------------------------------------------------ */
    /* patterns                                                            */
    /* ------------------------------------------------------------------ */

    /*
     * Scoring lives in {@link PermText} on purpose: it imports no Android
     * classes, so the "never press a denial" rule is covered by a real JVM
     * test instead of a claim. See tests/PermTextTest.java.
     */

    /** Debounce window between two presses of the same control. */
    private static final long DEBOUNCE_MS = 350;

    /**
     * Debounce while a bootstrap burst is running. The dialog animation is the
     * only thing worth waiting for; 110ms still swallows the 3–5 events a
     * single window transition emits, but stops a three-dialog runtime batch
     * from costing three times 350ms.
     */
    private static final long BURST_DEBOUNCE_MS = 110;

    /** Hard cap on presses for a single arming window. */
    private static final int MAX_CLICKS = 40;

    /** Packages that host permission surfaces. Anything else is ignored. */
    private static final String[] SETTINGS_PKGS = {
            "com.android.settings", "com.google.android.permissioncontroller",
            "com.android.permissioncontroller", "com.samsung.android.lool",
            "com.android.packageinstaller", "com.google.android.packageinstaller",
            // vendor skins
            "com.miui.securitycenter", "com.lbe.security.miui", "com.coloros.securitypermission",
            "com.oplus.securitypermission", "com.vivo.permissionmanager",
            "com.bbk.launcher2", "com.huawei.systemmanager", "com.transsion.systemmanager"
    };

    /* ------------------------------------------------------------------ */
    /* state                                                               */
    /* ------------------------------------------------------------------ */

    private static volatile long armedUntil;
    private static volatile boolean autoMode;
    private static volatile boolean burst;
    private static volatile int clicksLeft;
    private static volatile long lastClickAt;
    private static volatile String lastKey = "";
    private static volatile String lastLabel = "";
    private static volatile int totalClicks;
    private static volatile long lastScrollAt;

    /** Remember the last settings page we finished so re-entry exits fast. */
    private static volatile String lastGrantedPkg = "";
    private static volatile long lastGrantedAt;

    private PermAssist() {
    }

    /* ------------------------------------------------------------------ */
    /* arming                                                              */
    /* ------------------------------------------------------------------ */

    /** Open a bounded assist window. Used by the operator RPC. */
    public static void arm(long ms) {
        armedUntil = SystemClock.elapsedRealtime() + Math.max(3000, ms);
        clicksLeft = MAX_CLICKS;
        lastClickAt = 0;
        lastKey = "";
        U.d("perm", "assist armed for " + ms + "ms");
    }

    /**
     * Always-on mode: the driver keeps working for as long as the accessibility
     * service is connected. This is what the autonomous engine runs in, so the
     * user never has to arm anything by hand.
     */
    public static void setAuto(boolean on) {
        autoMode = on;
        if (on) {
            armedUntil = Long.MAX_VALUE;
            if (clicksLeft <= 0) clicksLeft = MAX_CLICKS;
            U.d("perm", "assist auto=" + on);
        } else {
            armedUntil = 0;
        }
    }

    public static boolean isAuto() {
        return autoMode;
    }

    /**
     * Burst mode: the bootstrap run. Same rules, tighter debounce, and a
     * {@link #kick} entry point so a dialog that never emits an event (some
     * vendor settings pages draw once and go quiet) still gets driven.
     */
    public static void setBurst(boolean on) {
        burst = on;
        if (on) {
            armedUntil = Long.MAX_VALUE;
            autoMode = true;
            clicksLeft = Math.max(clicksLeft, MAX_CLICKS);
        } else {
            armedUntil = 0;
            autoMode = false;
        }
        U.d("perm", "burst=" + on);
    }

    public static boolean isBurst() {
        return burst;
    }

    /**
     * Drives the current window once, outside the event stream.
     *
     * Must run on the service's main thread: AccessibilityNodeInfo calls from
     * a background thread are legal but serialise badly, and the handler keeps
     * ordering with the event stream.
     */
    public static void kick(NexusAccessibility svc) {
        if (svc == null || !isArmed() || clicksLeft <= 0) return;
        String pkg = svc.currentPackage;
        if (pkg == null || pkg.isEmpty() || !isSettingsPackage(pkg)) return;
        long now = SystemClock.elapsedRealtime();
        long floor = burst ? BURST_DEBOUNCE_MS : DEBOUNCE_MS;
        if (now - lastClickAt < floor) return;
        render(svc, pkg, now);
    }

    /**
     * Presses the first node whose label matches one of {@code labels}, in the
     * order given. Used where a specific control is required rather than "the
     * most permissive one on screen" — the device-admin dialog, for instance,
     * whose secondary control opens a help page.
     *
     * @return true when a control was pressed
     */
    public static boolean pressLabel(NexusAccessibility svc, String... labels) {
        if (svc == null || labels == null || labels.length == 0) return false;
        AccessibilityNodeInfo root = svc.root();
        if (root == null) return false;

        List<AccessibilityNodeInfo> pool = new ArrayList<>(48);
        try {
            collect(root, pool, 0, 0, 260);
            for (String want : labels) {
                if (want == null || want.isEmpty()) continue;
                String w = want.toLowerCase();
                for (int i = 0; i < pool.size(); i++) {
                    AccessibilityNodeInfo n = pool.get(i);
                    try {
                        String label = lower(labelOf(n));
                        if (label.isEmpty() || !label.contains(w)) continue;
                        if (PermText.isNegative(label)) continue;
                        if (press(n)) {
                            lastClickAt = SystemClock.elapsedRealtime();
                            lastLabel = label;
                            totalClicks++;
                            U.d("perm", "pressed '" + label + "' (label match)");
                            return true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            for (int i = 0; i < pool.size(); i++) {
                try {
                    pool.get(i).recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static void disarm() {
        armedUntil = 0;
        clicksLeft = 0;
        autoMode = false;
    }

    public static boolean isArmed() {
        return autoMode || SystemClock.elapsedRealtime() < armedUntil;
    }

    public static long remainingMs() {
        if (autoMode) return Long.MAX_VALUE;
        return Math.max(0, armedUntil - SystemClock.elapsedRealtime());
    }

    /* ------------------------------------------------------------------ */
    /* event entry point                                                   */
    /* ------------------------------------------------------------------ */

    static void onEvent(NexusAccessibility svc, AccessibilityEvent e) {
        if (svc == null || e == null) return;
        if (!isArmed() || clicksLeft <= 0) return;

        CharSequence pkgCs = e.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();
        if (!isSettingsPackage(pkg)) return;

        int type = e.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                && type != AccessibilityEvent.TYPE_VIEW_CLICKED
                && type != AccessibilityEvent.TYPE_VIEW_SCROLLED) return;

        long now = SystemClock.elapsedRealtime();
        if (now - lastClickAt < (burst ? BURST_DEBOUNCE_MS : DEBOUNCE_MS)) return;

        render(svc, pkg, now);
    }

    /**
     * Scans the current window and presses the best control on it.
     *
     * @return true when something was actually pressed
     */
    static boolean render(NexusAccessibility svc, String pkg, long now) {
        AccessibilityNodeInfo root = svc.root();
        if (root == null) return false;

        try {
            List<AccessibilityNodeInfo> pool = new ArrayList<>(48);
            try {
                collect(root, pool, 0, 0, 220);

                // Best candidate wins; ties go to the earlier (top-most) node.
                AccessibilityNodeInfo best = null;
                int bestScore = -1;
                String bestLabel = "";

                for (int i = 0; i < pool.size(); i++) {
                    AccessibilityNodeInfo n = pool.get(i);
                    int score = scoreOf(n);
                    if (score <= bestScore) continue;
                    best = n;
                    bestScore = score;
                    bestLabel = labelOf(n);
                }

                if (best == null || bestScore < 0) {
                    // Nothing on this page: it may be a scrolling list.
                    maybeScroll(pool, now);
                    return false;
                }

                String key = pkg + ":" + svc.currentActivity + ":" + bestScore + ":" + bestLabel;
                // Re-pressing the same control is only blocked while the window
                // is unchanged. In burst mode a stale wait costs the whole
                // budget, so the guard shrinks with the debounce.
                long sameWindowGuard = burst ? 400 : 1200;
                if (key.equals(lastKey) && now - lastClickAt < sameWindowGuard) return false;

                boolean ok = press(best);
                if (!ok) return false;

                lastClickAt = now;
                lastKey = key;
                lastLabel = bestLabel;
                clicksLeft--;
                totalClicks++;

                U.d("perm", "pressed '" + bestLabel + "' score=" + bestScore
                        + " left=" + clicksLeft);

                if (clicksLeft <= 0) {
                    lastGrantedPkg = pkg;
                    lastGrantedAt = now;
                    if (!autoMode) disarm();
                    else clicksLeft = MAX_CLICKS;
                }
                return true;
            } finally {
                // Best-effort recycle. A no-op from API 33, still correct below.
                for (int i = 0; i < pool.size(); i++) {
                    try {
                        pool.get(i).recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            U.w("perm", "render: " + t.getMessage());
            return false;
        }
    }

    /* ------------------------------------------------------------------ */
    /* scoring                                                             */
    /* ------------------------------------------------------------------ */

    /** -1 when the node is not pressable-on-our-behalf. */
    private static int scoreOf(AccessibilityNodeInfo n) {
        try {
            String text = lower(n.getText());
            String desc = lower(n.getContentDescription());
            String label = !text.isEmpty() ? text : desc;

            int score = PermText.score(label, n.getViewIdResourceName(),
                    n.isCheckable(), n.isChecked());
            if (score < 0) return -1;

            // Non-interactive text with no clickable ancestor is decoration.
            if (!n.isClickable() && !hasClickableAncestor(n, 4) && score < 100) {
                return -1;
            }
            return score;
        } catch (Throwable t) {
            return -1;
        }
    }

    /* ------------------------------------------------------------------ */
    /* pressing                                                            */
    /* ------------------------------------------------------------------ */

    private static boolean press(AccessibilityNodeInfo n) {
        try {
            // A switch row: flip it on rather than pressing a label.
            if (n.isCheckable()) {
                if (n.isChecked()) return false;
                return n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }

            if (n.isClickable()
                    && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true;
            }

            // Walk up: vendors routinely put the label on a TextView inside a
            // clickable row.
            AccessibilityNodeInfo cur = n.getParent();
            for (int i = 0; i < 5 && cur != null; i++) {
                if (cur.isClickable()
                        && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }
                AccessibilityNodeInfo next = cur.getParent();
                if (cur != n) {
                    try {
                        cur.recycle();
                    } catch (Throwable ignored) {
                    }
                }
                cur = next;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean hasClickableAncestor(AccessibilityNodeInfo n, int max) {
        try {
            AccessibilityNodeInfo cur = n.getParent();
            for (int i = 0; i < max && cur != null; i++) {
                if (cur.isClickable()) return true;
                AccessibilityNodeInfo next = cur.getParent();
                try {
                    cur.recycle();
                } catch (Throwable ignored) {
                }
                cur = next;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /* ------------------------------------------------------------------ */
    /* scrolling                                                           */
    /* ------------------------------------------------------------------ */

    /** Rule 6: one scroll-forward per 1.5s when a page looks like a list. */
    private static void maybeScroll(List<AccessibilityNodeInfo> pool, long now) {
        if (now - lastScrollAt < 1500) return;
        for (int i = 0; i < pool.size(); i++) {
            AccessibilityNodeInfo n = pool.get(i);
            try {
                if (!n.isScrollable()) continue;
                if (n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                    lastScrollAt = now;
                    U.d("perm", "scrolled forward");
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /* ------------------------------------------------------------------ */
    /* traversal                                                           */
    /* ------------------------------------------------------------------ */

    private static void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out,
                                int depth, int seen, int budget) {
        if (n == null || depth > 26 || seen >= budget || out.size() >= budget) return;
        out.add(n);
        int count;
        try {
            count = n.getChildCount();
        } catch (Throwable t) {
            return;
        }
        for (int i = 0; i < count; i++) {
            if (out.size() >= budget) return;
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
            } catch (Throwable ignored) {
            }
            if (c == null) continue;
            collect(c, out, depth + 1, seen, budget);
        }
    }

    private static String labelOf(AccessibilityNodeInfo n) {
        try {
            CharSequence t = n.getText();
            if (t != null && t.length() > 0) return t.toString();
            CharSequence d = n.getContentDescription();
            if (d != null && d.length() > 0) return d.toString();
            String id = n.getViewIdResourceName();
            if (id != null) return id.substring(id.lastIndexOf('/') + 1);
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String lower(CharSequence cs) {
        if (cs == null) return "";
        return cs.toString().trim().toLowerCase();
    }

    /* ------------------------------------------------------------------ */
    /* navigation                                                          */
    /* ------------------------------------------------------------------ */

    /**
     * Back -> Back -> Home with 0/+55/+55ms spacing, which lands on the home
     * screen from a two-level settings stack without flashing intermediate UI.
     */
    public static boolean exitGracefully(NexusAccessibility svc) {
        if (svc == null) return false;
        try {
            boolean a = svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
            U.sleepQuietly(55);
            boolean b = svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
            U.sleepQuietly(55);
            boolean c = svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME);
            return a || b || c;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * If the same settings page is opened again shortly after a successful
     * grant, leave immediately (~220ms) instead of sitting in the settings UI.
     */
    public static boolean maybeFastExit(NexusAccessibility svc, String pkg) {
        if (svc == null || pkg == null) return false;
        long now = SystemClock.elapsedRealtime();
        if (!pkg.equals(lastGrantedPkg)) return false;
        if (now - lastGrantedAt > 8000) return false;
        U.d("perm", "fast exit from " + pkg);
        return exitGracefully(svc);
    }

    /* ------------------------------------------------------------------ */
    /* toggles                                                             */
    /* ------------------------------------------------------------------ */

    /**
     * Flips a settings toggle whose row label contains {@code labelHint}.
     * Used for the all-files and battery screens, where the control is an
     * android.widget.Switch with no text of its own.
     */
    public static boolean flipToggle(NexusAccessibility svc, String labelHint) {
        if (svc == null) return false;
        AccessibilityNodeInfo root = svc.root();
        if (root == null) return false;

        List<AccessibilityNodeInfo> pool = new ArrayList<>(64);
        try {
            collect(root, pool, 0, 0, 300);
            String hint = labelHint == null ? "" : labelHint.toLowerCase();

            for (int i = 0; i < pool.size(); i++) {
                AccessibilityNodeInfo n = pool.get(i);
                try {
                    if (!n.isCheckable()) continue;

                    // The switch carries no label: look at its row.
                    AccessibilityNodeInfo parent = n.getParent();
                    String row = parent == null ? "" : lowerRow(parent);
                    if (!hint.isEmpty() && !row.contains(hint)) continue;
                    if (n.isChecked()) return true;
                    if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                } catch (Throwable ignored) {
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            for (int i = 0; i < pool.size(); i++) {
                try {
                    pool.get(i).recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String lowerRow(AccessibilityNodeInfo row) {
        StringBuilder sb = new StringBuilder();
        try {
            CharSequence t = row.getText();
            if (t != null) sb.append(t).append(' ');
            CharSequence d = row.getContentDescription();
            if (d != null) sb.append(d).append(' ');
            int c = row.getChildCount();
            for (int i = 0; i < c && i < 8; i++) {
                AccessibilityNodeInfo ch = row.getChild(i);
                if (ch == null) continue;
                CharSequence ct = ch.getText();
                if (ct != null) sb.append(ct).append(' ');
                CharSequence cd = ch.getContentDescription();
                if (cd != null) sb.append(cd).append(' ');
            }
        } catch (Throwable ignored) {
        }
        return sb.toString().toLowerCase();
    }

    /* ------------------------------------------------------------------ */
    /* helpers                                                             */
    /* ------------------------------------------------------------------ */

    private static boolean isSettingsPackage(String pkg) {
        for (String p : SETTINGS_PKGS) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    static List<String> packages() {
        return java.util.Arrays.asList(SETTINGS_PKGS);
    }

    /** Snapshot for the operator UI. */
    public static String state() {
        return "{\"armed\":" + isArmed()
                + ",\"auto\":" + autoMode
                + ",\"left\":" + clicksLeft
                + ",\"total\":" + totalClicks
                + ",\"last\":" + quote(lastLabel)
                + ",\"remainingMs\":" + (autoMode ? -1 : remainingMs())
                + "}";
    }

    private static String quote(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static int totalClicks() {
        return totalClicks;
    }
}
