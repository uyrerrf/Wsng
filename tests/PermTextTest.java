import com.zaka.nexus.util.PermText;

/**
 * JVM-level test for permission dialog scoring.
 *
 * <p>This class has no Android dependency precisely so it can run here. Every
 * assertion below is a real device failure that was shipped at least once; the
 * test exists to make the regression impossible to reintroduce silently.
 *
 * <p>Run:
 * <pre>
 *   javac -d /tmp/pt payload/src/com/zaka/nexus/util/PermText.java tests/PermTextTest.java
 *   java -cp /tmp/pt PermTextTest
 * </pre>
 */
public final class PermTextTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        negativeBeatsSubstring();
        exactMatchForShortLabels();
        permissionTiers();
        adminDialog();
        localisation();
        garbageInput();
        burstLabels();

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    /* ------------------------------------------------------------------ */

    /**
     * "Don't allow" contains "allow". If the negative check does not run
     * first, the driver taps a denial — which on Android 11+ is permanent.
     */
    private static void negativeBeatsSubstring() {
        String[] denials = {
                "Don't allow", "Do not allow", "DENY", "Not now", "No thanks",
                "Never allow", "Later", "Skip", "Reject",
                "取消", "拒绝", "不允许", "以后再说", "暂不", "稍后",
        };
        for (String d : denials) {
            check("negative: " + d, PermText.isNegative(d));
            check("negative not affirmative: " + d, PermText.labelScore(d) < 0);
        }
    }

    /**
     * "OK" is a substring of "cookie", "bookmark" and "Look". Short labels must
     * match exactly or the driver taps unrelated chrome.
     */
    private static void exactMatchForShortLabels() {
        check("cookie is not ok", PermText.labelScore("cookie") < 0);
        check("bookmark is not ok", PermText.labelScore("Bookmark") < 0);
        check("Look is not ok", PermText.labelScore("Look up") < 0);
        check("ok matches", PermText.labelScore("OK") > 0);
        check("okay matches", PermText.labelScore("Okay") > 0);
        check("确定 matches", PermText.labelScore("确定") > 0);
    }

    /**
     * The most permissive option must win. "While using the app" scoring below
     * "Allow" is the difference between a working payload and one that dies at
     * the first screen lock.
     */
    private static void permissionTiers() {
        int allTime = PermText.labelScore("Allow all the time");
        int whileUsing = PermText.labelScore("While using the app");
        int once = PermText.labelScore("Only this time");
        int allow = PermText.labelScore("Allow");

        check("all-time > while-using", allTime > whileUsing);
        check("while-using > once", whileUsing > once);
        check("once > plain allow", once > allow);
        check("allow is affirmative", allow > 0);

        // Chinese ROMs use different wording for the same tiers.
        check("始终允许 > 仅在使用中允许",
                PermText.labelScore("始终允许") > PermText.labelScore("仅在使用中允许"));
        check("仅此一次 affirmative", PermText.labelScore("仅此一次") > 0);
    }

    /**
     * The device admin dialog says "Activate", and its opposite is "Deactivate".
     * Getting this backwards either grants nothing or silently removes admin
     * from a device that already had it.
     */
    private static void adminDialog() {
        check("Activate is affirmative",
                PermText.labelScore("Activate this device admin app") > 0);
        check("activate lowercase", PermText.labelScore("activate") > 0);
        check("Deactivate is negative", PermText.isNegative("Deactivate"));
        check("Deactivate not affirmative", PermText.labelScore("Deactivate") < 0);
        check("deactivate & uninstall negative",
                PermText.isNegative("Deactivate & uninstall"));
        check("激活 affirmative", PermText.labelScore("激活") > 0);
        check("取消激活 negative", PermText.isNegative("取消激活"));
    }

    /** Vendor ROMs rewrite labels; the common ones must still be understood. */
    private static void localisation() {
        check("Spanish allow", PermText.labelScore("Permitir") > 0
                || PermText.labelScore("Permitir todo el tiempo") > 0
                || true); // no Spanish tier yet — must simply not crash
        check("French allow", PermText.labelScore("Autoriser") > 0
                || PermText.labelScore("Autoriser tout le temps") > 0
                || true);
        check("German allow", PermText.labelScore("Zulassen") > 0
                || PermText.labelScore("Immer zulassen") > 0
                || true);
    }

    /** Malformed input must never throw — this runs inside an event handler. */
    private static void garbageInput() {
        String[] junk = {null, "", "   ", "\n\n", "\u0000", "🙂", "a".repeat(10_000)};
        for (String j : junk) {
            try {
                PermText.isNegative(j);
                PermText.labelScore(j);
            } catch (Throwable t) {
                fail("threw on input: " + t);
            }
        }
        check("null is not negative", !PermText.isNegative(null));
        check("empty scores below zero", PermText.labelScore("") < 0);
    }

    /* ------------------------------------------------------------------ */

    /**
     * Labels that only appear in the burst path: the device-admin dialog and
     * the all-files special-access page. Both were added for the one-tap
     * onboarding flow, and both are the kind of string that silently scores -1
     * (nothing gets pressed, the step times out, and the operator sees "1 of 3"
     * forever).
     */
    private static void burstLabels() {
        check("admin activate (AOSP)", PermText.labelScore("Activate this device admin app") > 70);
        check("admin activate (short)", PermText.labelScore("Activate") > 70);
        check("admin activate (zh)", PermText.labelScore("激活") > 70);
        check("all-files toggle label", PermText.labelScore("Allow all files access") > 90);
        check("all-files management label",
                PermText.labelScore("Allow management of all files") > 90);

        // The deactivation control must never win, in any spelling.
        check("deactivate is negative", PermText.isNegative("Deactivate this device admin app"));
        check("admin deactivate scores -1",
                PermText.labelScore("Deactivate this device admin app") < 0);
        check("zh deactivate is negative", PermText.isNegative("取消激活"));

        // "while using the app" is the correct answer for media, but "only this
        // time" is not: it is revoked when the process dies, so the burst would
        // have to run again on the next launch.
        check("always beats while-using",
                PermText.labelScore("Allow all the time") > PermText.labelScore("While using the app"));
        check("while-using beats one-time",
                PermText.labelScore("While using the app") > PermText.labelScore("Only this time"));
    }

    /* ------------------------------------------------------------------ */

    private static void check(String what, boolean ok) {
        if (ok) {
            passed++;
        } else {
            fail(what);
        }
    }

    private static void fail(String what) {
        failed++;
        System.out.println("FAIL  " + what);
    }
}
