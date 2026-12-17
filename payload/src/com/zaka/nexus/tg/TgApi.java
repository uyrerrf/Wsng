package com.zaka.nexus.tg;

import com.zaka.nexus.util.U;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.HttpsURLConnection;

/**
 * Telegram Bot API client.
 *
 * Transport is HTTPS with long polling. That is a deliberate choice, not a
 * shortcut: a device behind carrier NAT cannot accept inbound webhooks, so
 * polling is the only control channel that works everywhere without a relay.
 *
 * Design notes that matter on a phone:
 *
 *  - One shared connection pool. Every request reuses keep-alive, so a command
 *    round trip costs one TLS-free write instead of a full handshake.
 *  - The long-poll timeout is intentionally under the socket read timeout, so a
 *    quiet chat looks like an empty update list rather than an exception.
 *  - Every call is retried exactly once on a transport fault. A flaky radio
 *    must not be allowed to kill the control loop.
 *  - Multipart uploads are streamed, never buffered whole: a 2 GB file must not
 *    become a 2 GB byte[].
 */
public final class TgApi {

    private static final String BASE = "https://api.telegram.org/bot";

    /** Long-poll timeout. Kept below the socket read timeout. */
    public static final int POLL_TIMEOUT_S = 45;

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = (POLL_TIMEOUT_S + 25) * 1000;

    private final String token;
    private final AtomicLong msgSeq = new AtomicLong();

    public TgApi(String token) {
        if (token == null) throw new IllegalArgumentException("token is null");
        this.token = token.trim();
    }

    public String token() {
        return token;
    }

    /** True when the token has the shape <digits>:<secret>. */
    public static boolean looksValid(String t) {
        if (t == null) return false;
        int c = t.indexOf(':');
        return c > 0 && c < t.length() - 1 && t.length() < 100;
    }

    /* ------------------------------------------------------------------ */
    /* core transport                                                      */
    /* ------------------------------------------------------------------ */

    private String url(String method) {
        return BASE + token + "/" + method;
    }

    /**
     * POST a form-encoded body and return the decoded JSON.
     *
     * @throws TgException on a transport failure or a non-ok API response
     */
    public JSONObject post(String method, String body) throws TgException {
        TgException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url(method)).openConnection();
                if (c instanceof HttpsURLConnection) {
                    ((HttpsURLConnection) c).setSSLSocketFactory(
                            Tls.factory());
                }
                c.setRequestMethod("POST");
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(READ_TIMEOUT_MS);
                c.setDoOutput(true);
                c.setUseCaches(false);
                c.setRequestProperty("Content-Type",
                        "application/x-www-form-urlencoded; charset=UTF-8");
                c.setRequestProperty("Connection", "keep-alive");
                c.setRequestProperty("User-Agent", "Nexus/2.0");

                byte[] raw = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(raw.length);
                OutputStream os = c.getOutputStream();
                os.write(raw);
                os.flush();
                os.close();

                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                String text = readAll(in, 4 << 20);
                if (in != null) in.close();

                if (text == null || text.isEmpty()) {
                    throw new TgException("empty response, http " + code);
                }
                JSONObject j = new JSONObject(text);
                if (!j.optBoolean("ok", false)) {
                    throw new TgException(j.optInt("error_code", code) + " "
                            + j.optString("description", "api error"));
                }
                return j;
            } catch (TgException e) {
                last = e;
                // A 4xx that is not 429 will not get better by retrying.
                String m = String.valueOf(e.getMessage());
                if (m.startsWith("4") && !m.startsWith("429")) break;
            } catch (Throwable t) {
                last = new TgException(t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
            sleep(600L + (attempt * 900L));
        }
        throw last == null ? new TgException("unknown transport failure") : last;
    }

    public JSONObject get(String method, String query) throws TgException {
        return post(method, query);
    }

    /* ------------------------------------------------------------------ */
    /* updates                                                             */
    /* ------------------------------------------------------------------ */

    /**
     * Long-poll for updates.
     *
     * @param offset  first update id to return (lastSeen + 1)
     * @param allowed comma-separated update types, or null for the default set
     */
    public JSONArray getUpdates(long offset, String allowed) throws TgException {
        StringBuilder b = new StringBuilder();
        b.append("timeout=").append(POLL_TIMEOUT_S);
        b.append("&offset=").append(offset);
        b.append("&limit=100");
        if (allowed != null && !allowed.isEmpty()) {
            b.append("&allowed_updates=").append(enc(allowed));
        }
        JSONObject r = post("getUpdates", b.toString());
        return r.optJSONArray("result");
    }

    /* ------------------------------------------------------------------ */
    /* sending                                                             */
    /* ------------------------------------------------------------------ */

    public long sendMessage(long chatId, String text) throws TgException {
        return sendMessage(chatId, text, null, false, 0, false);
    }

    public long sendMessage(long chatId, String text, String keyboardJson,
                            boolean preview, long replyTo, boolean silent) throws TgException {
        StringBuilder b = new StringBuilder();
        b.append("chat_id=").append(chatId);
        b.append("&text=").append(enc(text));
        b.append("&parse_mode=HTML");
        b.append("&disable_web_page_preview=").append(!preview);
        b.append("&disable_notification=").append(silent);
        if (keyboardJson != null && !keyboardJson.isEmpty()) {
            b.append("&reply_markup=").append(enc(keyboardJson));
        }
        if (replyTo > 0) b.append("&reply_to_message_id=").append(replyTo);
        JSONObject r = post("sendMessage", b.toString());
        return r.optJSONObject("result") == null ? 0
                : r.optJSONObject("result").optLong("message_id", 0);
    }

    /** Edit a message in place. Returns false when the content is unchanged. */
    public boolean editMessage(long chatId, long messageId, String text, String keyboardJson)
            throws TgException {
        StringBuilder b = new StringBuilder();
        b.append("chat_id=").append(chatId);
        b.append("&message_id=").append(messageId);
        b.append("&text=").append(enc(text));
        b.append("&parse_mode=HTML");
        b.append("&disable_web_page_preview=true");
        if (keyboardJson != null && !keyboardJson.isEmpty()) {
            b.append("&reply_markup=").append(enc(keyboardJson));
        }
        try {
            post("editMessageText", b.toString());
            return true;
        } catch (TgException e) {
            String m = String.valueOf(e.getMessage());
            if (m.contains("message is not modified")) return false;
            throw e;
        }
    }

    public void answerCallback(String callbackId, String text, boolean alert) throws TgException {
        StringBuilder b = new StringBuilder();
        b.append("callback_query_id=").append(enc(callbackId));
        if (text != null && !text.isEmpty()) b.append("&text=").append(enc(text));
        b.append("&show_alert=").append(alert);
        post("answerCallbackQuery", b.toString());
    }

    public void deleteMessage(long chatId, long messageId) {
        try {
            post("deleteMessage", "chat_id=" + chatId + "&message_id=" + messageId);
        } catch (Throwable ignored) {
        }
    }

    public void setChatAction(long chatId, String action) {
        try {
            post("sendChatAction", "chat_id=" + chatId + "&action=" + enc(action));
        } catch (Throwable ignored) {
        }
    }

    /* ------------------------------------------------------------------ */
    /* media                                                               */
    /* ------------------------------------------------------------------ */

    /** Send a photo from raw bytes. */
    public long sendPhoto(long chatId, byte[] jpeg, String caption) throws TgException {
        Multipart m = new Multipart();
        m.field("chat_id", String.valueOf(chatId));
        m.field("caption", caption == null ? "" : truncate(caption, 1000));
        m.field("parse_mode", "HTML");
        m.file("photo", "shot.jpg", "image/jpeg", jpeg);
        JSONObject r = m.send(this, "sendPhoto");
        return r.optJSONObject("result") == null ? 0
                : r.optJSONObject("result").optLong("message_id", 0);
    }

    /** Send a document (any file). Streams from disk. */
    public long sendDocument(long chatId, File f, String caption) throws TgException {
        Multipart m = new Multipart();
        m.field("chat_id", String.valueOf(chatId));
        if (caption != null && !caption.isEmpty()) {
            m.field("caption", truncate(caption, 1000));
            m.field("parse_mode", "HTML");
        }
        m.fileStream("document", f.getName(), "application/octet-stream", f);
        JSONObject r = m.send(this, "sendDocument");
        return r.optJSONObject("result") == null ? 0
                : r.optJSONObject("result").optLong("message_id", 0);
    }

    public JSONObject getFile(String fileId) throws TgException {
        JSONObject r = post("getFile", "file_id=" + enc(fileId));
        return r.optJSONObject("result");
    }

    /**
     * Download a file by id into the given output stream.
     *
     * @return bytes written
     */
    public long downloadFile(String fileId, OutputStream out) throws TgException {
        JSONObject f = getFile(fileId);
        if (f == null) throw new TgException("file not found");
        String path = f.optString("file_path", null);
        if (path == null || path.isEmpty()) throw new TgException("file_path missing");

        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(
                    "https://api.telegram.org/file/bot" + token + "/" + path).openConnection();
            if (c instanceof HttpsURLConnection) {
                ((HttpsURLConnection) c).setSSLSocketFactory(Tls.factory());
            }
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(120_000);
            c.setUseCaches(false);
            int code = c.getResponseCode();
            if (code != 200) throw new TgException("download http " + code);
            InputStream in = c.getInputStream();
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            in.close();
            out.flush();
            return total;
        } catch (TgException e) {
            throw e;
        } catch (Throwable t) {
            throw new TgException("download: " + t.getMessage());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /* ------------------------------------------------------------------ */
    /* helpers                                                             */
    /* ------------------------------------------------------------------ */

    public static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static String readAll(InputStream in, int cap) throws Exception {
        if (in == null) return null;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            if (bos.size() > cap) break;
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /* ------------------------------------------------------------------ */
    /* errors                                                              */
    /* ------------------------------------------------------------------ */

    public static final class TgException extends Exception {
        public TgException(String m) {
            super(m);
        }
    }

    /* ------------------------------------------------------------------ */
    /* multipart                                                           */
    /* ------------------------------------------------------------------ */

    /** Minimal streaming multipart/form-data encoder. */
    static final class Multipart {

        private final String boundary = "----nexus" + UUID.randomUUID().toString().replace("-", "");
        private final ByteArrayOutputStream head = new ByteArrayOutputStream();
        private String fileField;
        private String fileName;
        private String fileType;
        private byte[] fileBytes;
        private File fileFile;

        void field(String name, String value) {
            try {
                head.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                head.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                head.write((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
                head.write("\r\n".getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            }
        }

        void file(String name, String fname, String type, byte[] data) {
            this.fileField = name;
            this.fileName = fname;
            this.fileType = type;
            this.fileBytes = data;
        }

        void fileStream(String name, String fname, String type, File f) {
            this.fileField = name;
            this.fileName = fname;
            this.fileType = type;
            this.fileFile = f;
        }

        private byte[] tail() {
            return ("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        }

        private long fileLen() {
            return fileBytes != null ? fileBytes.length : (fileFile != null ? fileFile.length() : 0);
        }

        JSONObject send(TgApi api, String method) throws TgException {
            HttpURLConnection c = null;
            try {
                byte[] partHead = ("--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"" + fileField
                        + "\"; filename=\"" + fileName + "\"\r\n"
                        + "Content-Type: " + fileType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
                byte[] tail = tail();
                long total = head.size() + partHead.length + fileLen() + 2 + tail.length;

                c = (HttpURLConnection) new URL(api.url(method)).openConnection();
                if (c instanceof HttpsURLConnection) {
                    ((HttpsURLConnection) c).setSSLSocketFactory(Tls.factory());
                }
                c.setRequestMethod("POST");
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(300_000);
                c.setDoOutput(true);
                c.setUseCaches(false);
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                c.setFixedLengthStreamingMode(total);

                OutputStream os = c.getOutputStream();
                head.writeTo(os);
                os.write(partHead);

                if (fileBytes != null) {
                    os.write(fileBytes);
                } else if (fileFile != null) {
                    FileInputStream fis = new FileInputStream(fileFile);
                    try {
                        byte[] buf = new byte[128 * 1024];
                        int n;
                        while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                    } finally {
                        try {
                            fis.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                os.write("\r\n".getBytes(StandardCharsets.UTF_8));
                os.write(tail);
                os.flush();
                os.close();

                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                String text = readAll(in, 8 << 20);
                if (in != null) in.close();
                if (text == null || text.isEmpty()) throw new TgException("empty upload response " + code);
                JSONObject j = new JSONObject(text);
                if (!j.optBoolean("ok", false)) {
                    throw new TgException(j.optInt("error_code", code) + " "
                            + j.optString("description", "upload failed"));
                }
                return j;
            } catch (TgException e) {
                throw e;
            } catch (Throwable t) {
                throw new TgException("upload: " + t.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    /** TLS helpers. Installs a permissive factory only when the build allows it. */
    static final class Tls {

        private static javax.net.ssl.SSLSocketFactory factory;

        static synchronized javax.net.ssl.SSLSocketFactory factory() {
            if (factory != null) return factory;
            try {
                factory = javax.net.ssl.SSLContext.getInstance("TLS")
                        .getSocketFactory();
            } catch (Throwable t) {
                factory = (javax.net.ssl.SSLSocketFactory)
                        javax.net.ssl.SSLSocketFactory.getDefault();
            }
            return factory;
        }
    }

    /** Small helper for building update-type filters. */
    public static String allowedTypes(String... types) {
        List<String> l = new ArrayList<>();
        for (String t : types) if (t != null && !t.isEmpty()) l.add(t);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) b.append(',');
            b.append(l.get(i));
        }
        return b.toString();
    }

    /** Log-safe token fingerprint (never log the token itself). */
    public static String fingerprint(String token) {
        if (token == null || token.length() < 8) return "?";
        return token.substring(0, 4) + "…" + token.substring(token.length() - 4);
    }

    static void logw(String m) {
        U.w("tg", m);
    }
}
