package com.zaka.nexus;

import android.content.Context;
import android.content.SharedPreferences;

import com.zaka.nexus.util.U;

import java.util.ArrayList;
import java.util.List;

/**
 * Single source of truth for runtime configuration.
 *
 * <p>Values resolve in this order (later wins):
 * compiled defaults → SharedPreferences → Intent extras on CoreService.
 *
 * <p>Control plane is Telegram. The relay fields below are kept because the
 * media path can still fall back to it when P2P traversal fails on a
 * symmetric NAT, but they are no longer required for operation — an unconfigured
 * relay is a working deployment.
 */
public final class Config {

    /* ---------------- compiled defaults ---------------- */

    /**
     * Bot token from @BotFather. Empty disables the control plane entirely.
     *
     * <p>Set this before building. It is the only mandatory setting.
     */
    public static final String DEFAULT_TG_TOKEN = BuildConfig.TG_TOKEN_DEFAULT;

    /**
     * Chat id that is allowed to control this device. 0 means "unpaired" — the
     * device then accepts a single {@code /pair <code>} from any chat and binds
     * to it. Get the id from @userinfobot.
     */
    public static final long DEFAULT_TG_OWNER = BuildConfig.TG_OWNER_DEFAULT;

    /**
     * Pairing code. Only consulted while unpaired. Change it per deployment —
     * it is the only thing standing between a stranger and full control during
     * the window before the operator claims the device.
     */
    public static final String DEFAULT_TG_PAIR_CODE = BuildConfig.TG_PAIR_DEFAULT;

    /** Master switch for the Telegram control plane. */
    public static final boolean DEFAULT_TG_ENABLED = true;

    /* ---------------- P2P media ---------------- */

    /**
     * Shared secret for the UDP media transport. Generated per install when
     * empty; a fixed value is only useful for a fleet where the operator wants
     * the same token everywhere.
     */
    public static final String DEFAULT_P2P_TOKEN = "";

    /** Preferred capture defaults for a new P2P session. */
    public static final int DEFAULT_FPS = BuildConfig.FPS_DEFAULT;
    public static final int DEFAULT_QUALITY = BuildConfig.QUALITY_DEFAULT;
    public static final int DEFAULT_WIDTH = BuildConfig.WIDTH_DEFAULT;

    /* ---------------- relay fallback (optional) ---------------- */

    public static final String DEFAULT_HOST = "";
    public static final int DEFAULT_PORT = 8443;
    public static final String DEFAULT_PATH = "/ws/device";
    public static final boolean DEFAULT_TLS = true;
    public static final String DEFAULT_TOKEN = "";
    public static final boolean DEFAULT_ALLOW_SELF_SIGNED = true;

    /* ---------------- preference keys ---------------- */

    private static final String PREFS = "nexus";
    private static final String K_HOST = "host";
    private static final String K_PORT = "port";
    private static final String K_PATH = "path";
    private static final String K_TLS = "tls";
    private static final String K_TOKEN = "token";
    private static final String K_SELF_SIGNED = "self_signed";
    private static final String K_TG_TOKEN = "tg_token";
    private static final String K_TG_OWNER = "tg_owner";
    private static final String K_TG_PAIR = "tg_pair_code";
    private static final String K_TG_ENABLED = "tg_enabled";
    private static final String K_P2P_TOKEN = "p2p_token";

    /* ---------------- resolved values ---------------- */

    public static String host = DEFAULT_HOST;
    public static int port = DEFAULT_PORT;
    public static String path = DEFAULT_PATH;
    public static boolean tls = DEFAULT_TLS;
    public static String token = DEFAULT_TOKEN;
    public static boolean allowSelfSigned = DEFAULT_ALLOW_SELF_SIGNED;

    public static String tgToken = DEFAULT_TG_TOKEN;
    public static long tgOwner = DEFAULT_TG_OWNER;
    public static String tgPairCode = DEFAULT_TG_PAIR_CODE;
    public static boolean tgEnabled = DEFAULT_TG_ENABLED;
    public static String p2pToken = DEFAULT_P2P_TOKEN;

    private Config() {
    }

    /** Load persisted overrides into the static fields. Safe to call repeatedly. */
    public static synchronized void load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        host = p.getString(K_HOST, DEFAULT_HOST);
        port = p.getInt(K_PORT, DEFAULT_PORT);
        path = p.getString(K_PATH, DEFAULT_PATH);
        tls = p.getBoolean(K_TLS, DEFAULT_TLS);
        token = p.getString(K_TOKEN, DEFAULT_TOKEN);
        allowSelfSigned = p.getBoolean(K_SELF_SIGNED, DEFAULT_ALLOW_SELF_SIGNED);

        tgToken = p.getString(K_TG_TOKEN, DEFAULT_TG_TOKEN);
        tgOwner = p.getLong(K_TG_OWNER, DEFAULT_TG_OWNER);
        tgPairCode = p.getString(K_TG_PAIR, DEFAULT_TG_PAIR_CODE);
        tgEnabled = p.getBoolean(K_TG_ENABLED, DEFAULT_TG_ENABLED);
        p2pToken = p.getString(K_P2P_TOKEN, DEFAULT_P2P_TOKEN);
    }

    /** Persist the current values. */
    public static synchronized void save(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(K_HOST, host)
                .putInt(K_PORT, port)
                .putString(K_PATH, path)
                .putBoolean(K_TLS, tls)
                .putString(K_TOKEN, token)
                .putBoolean(K_SELF_SIGNED, allowSelfSigned)
                .putString(K_TG_TOKEN, tgToken)
                .putLong(K_TG_OWNER, tgOwner)
                .putString(K_TG_PAIR, tgPairCode)
                .putBoolean(K_TG_ENABLED, tgEnabled)
                .putString(K_P2P_TOKEN, p2pToken)
                .apply();
    }

    /* ------------------------------------------------------------------ */
    /* derived                                                             */
    /* ------------------------------------------------------------------ */

    /** ws:// or wss:// */
    public static String scheme() {
        return tls ? "wss" : "ws";
    }

    /** Full relay URL, query included. Empty when no relay is configured. */
    public static String url() {
        if (host == null || host.isEmpty()) return "";
        String p = path.startsWith("/") ? path : "/" + path;
        return scheme() + "://" + host + ":" + port + p;
    }

    /**
     * Authorised chat ids.
     *
     * <p>A single owner is the normal case; the list form exists so a team can
     * be provisioned without a second config mechanism. Duplicates are removed
     * and 0 is never included — an accidental zero would otherwise match the
     * "unknown" chat id the API reports for malformed updates.
     */
    public static List<Long> tgChatIds() {
        List<Long> out = new ArrayList<>(2);
        if (tgOwner > 0) out.add(tgOwner);
        return out;
    }

    /**
     * Media transport secret.
     *
     * <p>Generated on first use and persisted. A random 128-bit value is not
     * paranoia: this token is the only authentication on an open UDP port, and
     * a guessable one lets a stranger on the same network attach to the stream.
     */
    public static synchronized String p2pToken() {
        if (p2pToken != null && p2pToken.length() >= 16) return p2pToken;
        p2pToken = U.hex(U.randomBytes(16));
        Context ctx = App.ctx();
        if (ctx != null) {
            try {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(K_P2P_TOKEN, p2pToken).apply();
            } catch (Throwable ignored) {
            }
        }
        return p2pToken;
    }

    /** True when the control plane has everything it needs to start. */
    public static boolean controlPlaneConfigured() {
        return tgEnabled && tgToken != null && !tgToken.trim().isEmpty();
    }
}
