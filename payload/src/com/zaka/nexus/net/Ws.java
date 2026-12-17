package com.zaka.nexus.net;

import com.zaka.nexus.util.U;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Minimal RFC 6455 client.
 *
 * Written by hand on purpose: the payload ships with zero third-party
 * dependencies so the APK stays small and the network path stays auditable.
 *
 * Supported: binary/text messages, fragmentation on receive, ping/pong,
 * close handshake, optional TLS with either the platform trust store or a
 * permissive manager for self-signed relays. No extensions (permessage-deflate
 * is not negotiated) and no client-side fragmentation on send.
 */
public final class Ws implements Closeable {

    public interface Sink {
        /** A complete binary message arrived. */
        void onBinary(byte[] data);

        /** A complete text message arrived. */
        void onText(String text);

        /** The socket ended. Called exactly once. */
        void onClosed(String reason);
    }

    private static final int MAX_MESSAGE = 16 * 1024 * 1024;
    private static final int MAX_HEADER = 16 * 1024;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Sink sink;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object writeLock = new Object();
    private final SecureRandom rnd = new SecureRandom();

    private volatile long lastReadAt = System.currentTimeMillis();

    private Ws(Socket socket, InputStream in, OutputStream out, Sink sink) {
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.sink = sink;
    }

    /* ------------------------------------------------------------------ */
    /* connect                                                             */
    /* ------------------------------------------------------------------ */

    public static Ws connect(String host, int port, boolean tls, boolean allowSelfSigned,
                             String pathWithQuery, Map<String, String> extraHeaders,
                             int connectTimeoutMs, int readTimeoutMs, Sink sink) throws IOException {

        Socket raw = new Socket();
        raw.setTcpNoDelay(true);
        raw.setKeepAlive(true);
        raw.connect(new InetSocketAddress(host, port), connectTimeoutMs);

        Socket sock = raw;
        if (tls) {
            SSLSocket ssl = (SSLSocket) factory(allowSelfSigned).createSocket(raw, host, port, true);
            ssl.setUseClientMode(true);
            ssl.setSoTimeout(readTimeoutMs);
            ssl.startHandshake();
            sock = ssl;
        } else {
            raw.setSoTimeout(readTimeoutMs);
        }

        InputStream in = new BufferedInputStream(sock.getInputStream(), 64 * 1024);
        OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 64 * 1024);

        Ws ws = new Ws(sock, in, out, sink);
        ws.handshake(host, port, tls, pathWithQuery, extraHeaders);
        return ws;
    }

    private static SSLSocketFactory factory(boolean allowSelfSigned) throws IOException {
        try {
            if (!allowSelfSigned) {
                return (SSLSocketFactory) SSLSocketFactory.getDefault();
            }
            TrustManager[] tm = new TrustManager[]{new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }};
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tm, new SecureRandom());
            return ctx.getSocketFactory();
        } catch (Exception e) {
            throw new IOException("tls init: " + e.getMessage(), e);
        }
    }

    private void handshake(String host, int port, boolean tls, String path,
                           Map<String, String> extra) throws IOException {
        byte[] nonce = new byte[16];
        rnd.nextBytes(nonce);
        String key = android.util.Base64.encodeToString(nonce, android.util.Base64.NO_WRAP);

        StringBuilder req = new StringBuilder(256);
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host).append(':').append(port).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        req.append("User-Agent: Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36\r\n");
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        req.append("\r\n");

        out.write(U.utf8(req.toString()));
        out.flush();

        String head = readHead();
        String[] lines = head.split("\r\n");
        if (lines.length == 0 || !lines[0].contains("101")) {
            throw new IOException("handshake rejected: " + (lines.length > 0 ? lines[0] : "empty"));
        }
        Map<String, String> h = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) h.put(lines[i].substring(0, c).trim().toLowerCase(), lines[i].substring(c + 1).trim());
        }
        String accept = h.get("sec-websocket-accept");
        if (accept == null || !accept.equals(acceptFor(key))) {
            throw new IOException("bad ws accept header");
        }
        U.d("ws", "upgraded to " + (tls ? "wss" : "ws") + "://" + host + ":" + port + path);
    }

    private String readHead() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        int state = 0;
        while (buf.size() < MAX_HEADER) {
            int b = in.read();
            if (b == -1) throw new EOFException("closed during handshake");
            buf.write(b);
            // crude \r\n\r\n scanner
            if ((state == 0 && b == '\r') || (state == 1 && b == '\n')
                    || (state == 2 && b == '\r') || (state == 3 && b == '\n')) {
                state++;
                if (state == 4) return U.utf8(buf.toByteArray());
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        throw new IOException("handshake header too large");
    }

    private static String acceptFor(String key) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(U.utf8(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"));
            return android.util.Base64.encodeToString(d, android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    /* ------------------------------------------------------------------ */
    /* read loop                                                           */
    /* ------------------------------------------------------------------ */

    /** Blocks until the connection dies. Invokes {@link Sink} callbacks. */
    public void readLoop() {
        String reason = "eof";
        try {
            ByteArrayOutputStream fragment = null;
            int fragmentOp = 0;

            while (!closed.get()) {
                int b0 = in.read();
                if (b0 == -1) throw new EOFException("eof");
                int b1 = in.read();
                if (b1 == -1) throw new EOFException("eof");

                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;

                if (len == 126) {
                    len = ((long) readByte() << 8) | readByte();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
                }
                if (len < 0 || len > MAX_MESSAGE) throw new IOException("frame too large: " + len);

                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(mask, 4);
                }
                byte[] payload = new byte[(int) len];
                readFully(payload, (int) len);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                }
                lastReadAt = System.currentTimeMillis();

                switch (op) {
                    case 0x0: // continuation
                        if (fragment == null) throw new IOException("continuation without start");
                        fragment.write(payload);
                        if (fragment.size() > MAX_MESSAGE) throw new IOException("message too large");
                        if (fin) {
                            byte[] full = fragment.toByteArray();
                            fragment = null;
                            deliver(fragmentOp, full);
                        }
                        break;
                    case 0x1:
                    case 0x2:
                        if (fin) {
                            deliver(op, payload);
                        } else {
                            fragment = new ByteArrayOutputStream(Math.max(256, payload.length * 2));
                            fragment.write(payload);
                            fragmentOp = op;
                        }
                        break;
                    case 0x8:
                        reason = "close";
                        sendControl(0x8, new byte[0]);
                        throw new EOFException("peer closed");
                    case 0x9:
                        sendControl(0xA, payload);
                        break;
                    case 0xA:
                        // pong: RTT is tracked at the JSON layer, ignore here
                        break;
                    default:
                        break;
                }
            }
        } catch (SocketTimeoutException te) {
            reason = "timeout";
        } catch (Throwable t) {
            reason = (t.getMessage() == null) ? t.getClass().getSimpleName() : t.getMessage();
        } finally {
            close();
            if (sink != null) sink.onClosed(reason);
        }
    }

    private void deliver(int op, byte[] payload) {
        if (sink == null) return;
        if (op == 0x1) {
            sink.onText(U.utf8(payload));
        } else {
            sink.onBinary(payload);
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b == -1) throw new EOFException("eof");
        return b;
    }

    private void readFully(byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n == -1) throw new EOFException("eof");
            off += n;
        }
    }

    /* ------------------------------------------------------------------ */
    /* write                                                               */
    /* ------------------------------------------------------------------ */

    public boolean sendBinary(byte[] payload) {
        return send(0x2, payload);
    }

    public boolean sendText(String text) {
        return send(0x1, U.utf8(text));
    }

    private boolean send(int opcode, byte[] payload) {
        if (closed.get()) return false;
        try {
            synchronized (writeLock) {
                writeFrame(opcode, payload, true);
                out.flush();
            }
            return true;
        } catch (IOException e) {
            close();
            return false;
        }
    }

    private void sendControl(int opcode, byte[] payload) {
        if (closed.get()) return;
        try {
            synchronized (writeLock) {
                writeFrame(opcode, payload, true);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private void writeFrame(int opcode, byte[] payload, boolean mask) throws IOException {
        int len = payload.length;
        out.write(0x80 | (opcode & 0x0F));

        int maskBit = mask ? 0x80 : 0;
        if (len < 126) {
            out.write(maskBit | len);
        } else if (len <= 0xFFFF) {
            out.write(maskBit | 126);
            out.write((len >>> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(maskBit | 127);
            long l = len;
            for (int i = 7; i >= 0; i--) out.write((int) ((l >>> (8 * i)) & 0xFF));
        }

        if (mask) {
            byte[] key = new byte[4];
            rnd.nextBytes(key);
            out.write(key);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ key[i & 3]);
            out.write(masked);
        } else {
            out.write(payload);
        }
    }

    public boolean isOpen() {
        return !closed.get();
    }

    public long idleMs() {
        return System.currentTimeMillis() - lastReadAt;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
        U.d("ws", "socket closed");
    }
}
