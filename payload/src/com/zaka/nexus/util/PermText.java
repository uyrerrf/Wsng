package com.zaka.nexus.util;

import java.util.regex.Pattern;

/**
 * Pure text scoring for permission dialogs.
 *
 * Deliberately free of Android imports so it can be exercised on a plain JVM.
 * Every rule in here is a bug that shipped at least once:
 *
 *  - "Don't allow" contains "allow". Matching affirmatives without excluding
 *    negatives first is how a payload politely denies itself every permission
 *    it asks for. This is the single most dangerous line of code in the
 *    project, so it is isolated where it can be tested.
 *  - "OK" is a substring of "cookie", "bookmark" and "Look". Short labels only
 *    match exactly.
 *  - System dialog labels are localised, so resource IDs are scored separately
 *    and dominate.
 */
public final class PermText {

    /** Anything matching this is a refusal and is never a candidate. */
    private static final Pattern NEGATIVE = Pattern.compile(
            "(?i)(don'?t\\s*allow|do\\s*not\\s*allow|deny|not\\s*now|no\\s*thanks|"
                    + "never\\s*allow|later|skip|reject|"
                    // "deactivate" contains "activate": without this the admin
                    // dialog would be *removed* instead of granted.
                    + "deactivate|remove\\s+(device\\s+)?admin|"
                    + "取消|拒绝|不允许|以后再说|暂不|稍后|取消激活)");

    /** Most permissive first. Index into this maps to TIER_SCORE. */
    private static final String[][] TIERS = {
            {"allow all the time", "always allow", "all the time", "始终允许", "允许所有文件访问",
                    "allow all files access", "allow management of all files"},
            {"while using the app", "while in use", "allow only while", "仅在使用中允许", "使用应用时允许"},
            {"only this time", "just this once", "this time only", "仅此一次"},
            {"allow all", "allow", "允许", "全部允许", "允许访问"},
            // Device-admin activation. The dialog's positive control is
            // "Activate this device admin app"; a bare "activate" also covers
            // vendor rewrites and the shorter label on OneUI.
            {"activate this device admin app", "activate device admin", "activate",
                    "turn on", "enable", "开启", "启用", "打开", "激活", "激活此设备管理应用"},
            {"ok", "okay", "got it", "i got it", "done", "确定", "知道了", "好的"},
            {"continue", "accept", "agree", "i agree", "yes", "同意", "继续", "接受"},
            {"set up", "next", "start", "设置", "下一步", "开始"}
    };

    private static final int[] TIER_SCORE = {100, 95, 85, 80, 75, 60, 55, 45};

    /** Labels shorter than this may only match exactly, never as a substring. */
    private static final int SUBSTRING_MIN = 5;

    private PermText() {
    }

    /**
     * True when the text reads as a refusal. Checked before anything else, so
     * a label can never be both.
     */
    public static boolean isNegative(String text) {
        if (text == null || text.isEmpty()) return false;
        return NEGATIVE.matcher(text.trim().toLowerCase()).find();
    }

    /** Score for a visible label, or -1 when it is not an affirmative. */
    public static int labelScore(String label) {
        if (label == null) return -1;
        String l = label.trim().toLowerCase();
        if (l.isEmpty()) return -1;
        if (isNegative(l)) return -1;

        for (int t = 0; t < TIERS.length; t++) {
            for (String s : TIERS[t]) {
                if (l.equals(s)) return TIER_SCORE[t];
            }
        }
        // Substring pass. Only for labels long enough to be unambiguous.
        for (int t = 0; t < TIERS.length; t++) {
            for (String s : TIERS[t]) {
                if (s.length() < SUBSTRING_MIN) continue;
                if (l.contains(s)) return TIER_SCORE[t] - 5;
            }
        }
        return -1;
    }

    /**
     * Score for a resource ID, which is localisation-proof and therefore
     * dominates any text match.
     */
    public static int idScore(String viewId) {
        if (viewId == null || viewId.isEmpty()) return -1;
        String id = viewId.toLowerCase();

        if (id.contains("permission_allow_all") || id.contains("allow_all")) return 200;
        if (id.contains("permission_allow_foreground")) return 195;
        if (id.contains("permission_allow_one_time")) return 190;
        if (id.contains("permission_allow")) return 185;
        if (id.endsWith(":id/allow") || id.contains(":id/allow_")) return 180;
        if (id.endsWith(":id/ok") || id.endsWith(":id/positive")
                || id.endsWith(":id/button1") || id.endsWith(":id/confirm")) return 70;
        return -1;
    }

    /**
     * Combined score for a candidate node.
     *
     * @param label   visible text, may be empty
     * @param viewId  resource id, may be null
     * @param checkable whether the node is a switch/checkbox
     * @param checked   whether that switch is already on
     * @return -1 when the node must not be pressed
     */
    public static int score(String label, String viewId, boolean checkable, boolean checked) {
        // Rule 1: refusal wins over everything.
        if (isNegative(label)) return -1;

        int byLabel = labelScore(label);
        int byId = idScore(viewId);
        int score = Math.max(byLabel, byId);

        // Rule 5: an already-on switch is not something to press.
        if (score >= 0 && checkable && checked) return -1;

        return score;
    }
}
