package com.zaka.nexus.tg;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

/**
 * Message formatting.
 *
 * <p>Telegram's HTML mode supports exactly five tags and silently rejects the
 * whole message when it sees anything else. Every string that reaches the API
 * therefore goes through {@link #esc} first — a filename containing {@code <}
 * must not take the control channel down.
 *
 * <p>Layout rules: monospace for anything copyable, and hard limits per
 * message. Telegram caps a message at 4096 characters; anything longer is
 * truncated here rather than at the API, so the operator sees a clean "…" and
 * not a 400.
 */
public final class TgFormat {

    public static final int MAX_MESSAGE = 4000;

    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("HH:mm:ss", Locale.US);
    private static final SimpleDateFormat DATE_TIME =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);

    private TgFormat() {
    }

    /* ------------------------------------------------------------------ */
    /* escaping                                                            */
    /* ------------------------------------------------------------------ */

    public static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&':
                    b.append("&amp;");
                    break;
                case '<':
                    b.append("&lt;");
                    break;
                case '>':
                    b.append("&gt;");
                    break;
                default:
                    b.append(c);
            }
        }
        return b.toString();
    }

    /** Truncate to the API limit with a visible marker. */
    public static String cut(String s) {
        if (s == null) return "";
        if (s.length() <= MAX_MESSAGE) return s;
        return s.substring(0, MAX_MESSAGE - 20) + "\n… (truncated)";
    }

    public static String code(String s) {
        return "<code>" + esc(s) + "</code>";
    }

    public static String pre(String s) {
        return "<pre>" + esc(s) + "</pre>";
    }

    public static String bold(String s) {
        return "<b>" + esc(s) + "</b>";
    }

    public static String mono(String s) {
        return code(s);
    }

    public static String time(long ms) {
        return TIME.format(new Date(ms));
    }

    public static String dateTime(long ms) {
        return DATE_TIME.format(new Date(ms));
    }

    /* ------------------------------------------------------------------ */
    /* blocks                                                              */
    /* ------------------------------------------------------------------ */

    /** Key/value block, aligned, monospace. */
    public static String kv(String... pairs) {
        StringBuilder b = new StringBuilder();
        int width = 0;
        for (int i = 0; i < pairs.length; i += 2) {
            width = Math.max(width, pairs[i].length());
        }
        for (int i = 0; i < pairs.length; i += 2) {
            String k = pairs[i];
            String v = i + 1 < pairs.length ? pairs[i + 1] : "";
            b.append(k);
            for (int p = k.length(); p < width; p++) b.append(' ');
            b.append("  ").append(v == null ? "" : v).append('\n');
        }
        return b.toString();
    }

    /** A titled section with a rule under it. */
    public static String section(String title, String body) {
        return bold(title) + "\n" + (body == null ? "" : body) + "\n";
    }

    public static String bullet(String s) {
        return "• " + s + "\n";
    }

    public static String statusDot(boolean ok) {
        return ok ? "🟢" : "🔴";
    }

    public static String bar(double fraction, int width) {
        int n = (int) Math.round(Math.max(0, Math.min(1, fraction)) * width);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < width; i++) b.append(i < n ? '█' : '░');
        return b.toString();
    }

    public static String bytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", n / 1048576.0);
        return String.format(Locale.US, "%.2f GB", n / 1073741824.0);
    }

    public static String duration(long ms) {
        long s = ms / 1000;
        if (s < 60) return s + "s";
        long m = s / 60;
        s = s % 60;
        if (m < 60) return m + "m " + s + "s";
        long h = m / 60;
        m = m % 60;
        if (h < 24) return h + "h " + m + "m";
        return (h / 24) + "d " + (h % 24) + "h";
    }

    /* ------------------------------------------------------------------ */
    /* json rendering                                                      */
    /* ------------------------------------------------------------------ */

    /**
     * Render an arbitrary JSON object as an indented key/value tree.
     *
     * <p>Used for command results so the operator can read them without the
     * console. Depth and breadth are capped: a package scan can return
     * thousands of entries and the message budget is 4096 characters.
     */
    public static String json(JSONObject o) {
        if (o == null) return "(null)";
        StringBuilder b = new StringBuilder();
        render(b, o, 0, 0);
        return b.toString();
    }

    private static int render(StringBuilder b, Object v, int indent, int depth) {
        if (b.length() > MAX_MESSAGE - 200) return b.length();
        if (depth > 6) {
            b.append("…");
            return b.length();
        }
        String pad = repeat("  ", indent);

        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            Iterator<String> it = o.keys();
            int n = 0;
            while (it.hasNext() && n++ < 40) {
                String k = it.next();
                Object val = o.opt(k);
                b.append(pad).append(k).append(": ");
                if (val instanceof JSONObject || val instanceof JSONArray) {
                    b.append('\n');
                    render(b, val, indent + 1, depth + 1);
                } else {
                    b.append(scalar(val)).append('\n');
                }
            }
            if (n >= 40) b.append(pad).append("…\n");
        } else if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            int n = Math.min(a.length(), 25);
            for (int i = 0; i < n; i++) {
                Object val = a.opt(i);
                b.append(pad).append("• ");
                if (val instanceof JSONObject || val instanceof JSONArray) {
                    b.append('\n');
                    render(b, val, indent + 1, depth + 1);
                } else {
                    b.append(scalar(val)).append('\n');
                }
            }
            if (a.length() > n) b.append(pad).append("… +").append(a.length() - n).append(" more\n");
        } else {
            b.append(pad).append(scalar(v)).append('\n');
        }
        return b.length();
    }

    private static String scalar(Object v) {
        if (v == null || v == JSONObject.NULL) return "—";
        String s = String.valueOf(v);
        return s.length() > 400 ? s.substring(0, 400) + "…" : s;
    }

    private static String repeat(String s, int n) {
        StringBuilder b = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) b.append(s);
        return b.toString();
    }

    /* ------------------------------------------------------------------ */
    /* command parsing                                                     */
    /* ------------------------------------------------------------------ */

    /** Split "/cmd@bot arg1 arg2" into {cmd, rest}. */
    public static String[] splitCommand(String text) {
        if (text == null) return new String[]{"", ""};
        String t = text.trim();
        if (!t.startsWith("/")) return new String[]{"", t};
        int sp = t.indexOf(' ');
        String cmd = sp < 0 ? t.substring(1) : t.substring(1, sp);
        int at = cmd.indexOf('@');
        if (at > 0) cmd = cmd.substring(0, at);
        String rest = sp < 0 ? "" : t.substring(sp + 1).trim();
        return new String[]{cmd.toLowerCase(Locale.US), rest};
    }

    /** Split a reply tree "a:b:c" into parts. */
    public static String[] parts(String data) {
        if (data == null || data.isEmpty()) return new String[0];
        return data.split(":", -1);
    }

    public static int atoi(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    public static long atol(String s, long def) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }
}
