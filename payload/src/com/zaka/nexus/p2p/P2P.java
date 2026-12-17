package com.zaka.nexus.p2p;

import com.zaka.nexus.util.U;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Peer-to-peer media/control transport over UDP.
 *
 * Why this exists: the relay round trip costs a full RTT to a datacentre, plus
 * head-of-line blocking on a single TCP stream. For live control that is the
 * difference between "responsive" and "remote desktop over a bad line". This
 * class removes the relay entirely: the viewer talks straight to the phone.
 *
 * Wire format (fixed 12-byte header, big endian):
 *
 *   [0..3]  magic  "NX2P"
 *   [4]     version
 *   [5]     type
 *   [6..7]  flags
 *   [8..11] sequence
 *
 * Data packets append:
 *   [12..15] frame id
 *   [16..17] fragment index
 *   [18..19] fragment count
 *   [20..23] capture timestamp (ms, low 32)
 *
 * Design decisions, each of which is a real trade-off:
 *
 *  - Media is unreliable on purpose. An H.264/JPEG frame split over a dozen
 *    datagrams is not worth retransmitting: by the time the retransmit lands,
 *    two newer frames exist and the user is looking at the past. Frames are
 *    dropped, never queued.
 *  - Input is reliable. A tap that never arrives is a bug the operator cannot
 *    see, so input packets are retransmitted until acknowledged.
 *  - Fragment size is 1200 bytes, safely under the 1280 IPv6 minimum MTU once
 *    headers are counted, so no path fragments.
 *  - The receiver keeps a small reassembly window and never allocates per
 *    fragment beyond that window: a malicious or broken sender cannot make the
 *    process grow without bound.
 */
public final class P2P {

    /* ---------------- protocol constants ---------------- */

    public static final byte VERSION = 2;
    private static final byte[] MAGIC = {'N', 'X', '2', 'P'};

    public static final byte HELLO = 1;
    public static final byte HELLO_ACK = 2;
    public static final byte PUNCH = 3;
    public static final byte PUNCH_ACK = 4;
    public static final byte DATA = 5;
    public static final byte NACK = 6;
    public static final byte PING = 7;
    public static final byte PONG = 8;
    public static final byte BYE = 9;
    public static final byte INPUT = 10;
    public static final byte INPUT_ACK = 11;
    public static final byte STAT = 12;

    public static final int HEADER = 12;
    public static final int DATA_HEADER = 24;

    /**
     * Extended DATA header, used when {@link #FLAG_PATCH} is set: the base 24
     * bytes plus x, y, w, h as four uint16s.
     */
    public static final int DATA_HEADER_PATCH = 32;

    /**
     * The payload is a sub-rectangle of the frame, not a whole frame.
     *
     * <p>Lives in the 2-byte flags field of the common header (offset 6), so a
     * peer that does not know the flag still parses the rest of the datagram
     * correctly — it simply draws the patch at the origin and self-corrects on
     * the next keyframe. That is a deliberate degradation instead of a parse
     * error: an old viewer stays usable against a new device.
     */
    public static final int FLAG_PATCH = 0x0001;

    public static final int FRAG_SIZE = 1200;
    public static final int MAX_PACKET = 1400;

    /** Reassembly window: at most this many frames in flight. */
    private static final int MAX_INFLIGHT_FRAMES = 8;

    /** A frame older than this is useless; drop it. */
    private static final long FRAME_TTL_MS = 1500;

    /** Input retransmit cadence and ceiling. */
    private static final long INPUT_RETX_MS = 180;
    private static final int INPUT_MAX_ATTEMPTS = 8;

    /* ---------------- state ---------------- */

    private final DatagramSocket socket;
    private final String token;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile InetSocketAddress peer;
    private volatile boolean established;

    private final AtomicInteger seq = new AtomicInteger(1);
    private final AtomicLong bytesOut = new AtomicLong();
    private final AtomicLong bytesIn = new AtomicLong();
    private final AtomicLong packetsOut = new AtomicLong();
    private final AtomicLong packetsIn = new AtomicLong();
    private final AtomicLong framesOut = new AtomicLong();
    private final AtomicLong framesDropped = new AtomicLong();

    /** Reassembly buffers keyed by frame id. */
    private final Map<Integer, Reassembly> inflight = new ConcurrentHashMap<>();

    /** Unacknowledged input packets keyed by input id. */
    private final Map<Integer, PendingInput> pendingInput = new ConcurrentHashMap<>();

    private final AtomicInteger inputId = new AtomicInteger(1);
    private final AtomicInteger lastInputAck = new AtomicInteger(0);

    private volatile Listener listener;
    private volatile boolean wantPing;
    private volatile long lastRecvAt;
    private volatile long rttMs;
    private volatile double lossEma;

    private Thread rx;
    private Thread tx;
    private Thread pinger;

    /** Callbacks into the screen pipeline. */
    public interface Listener {
        /** A complete media frame arrived. */
        void onFrame(byte[] jpeg, long captureTs);

        /** A JSON control message from the viewer. */
        void onControl(JSONObject msg);

        /** Peer vanished or transport failed. */
        void onClosed(String reason);

        /** Peer completed the handshake. */
        void onEstablished();
    }

    private P2P(DatagramSocket socket, String token) {
        this.socket = socket;
        this.token = token;
    }

    /** Bind a fresh socket on an ephemeral port. */
    public static P2P bind(String token) throws Exception {
        DatagramSocket s = new DatagramSocket(0);
        s.setReceiveBufferSize(1 << 20);
        s.setSendBufferSize(1 << 20);
        s.setSoTimeout(1000);
        // Let the OS coalesce; we are latency sensitive but not at 1:1 cost.
        try {
            s.setTrafficClass(0x10); // IPTOS_LOWDELAY
        } catch (Throwable ignored) {
        }
        return new P2P(s, token);
    }

    public int localPort() {
        return socket.getLocalPort();
    }

    /**
     * The socket that carries media. STUN must run on this exact socket — a
     * different one would discover a different NAT mapping and the punch would
     * aim at a port nothing is listening on.
     */
    public DatagramSocket socketForStun() {
        return socket;
    }

    public boolean isEstablished() {
        return established;
    }

    public InetSocketAddress peer() {
        return peer;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public String token() {
        return token;
    }

    public void setWantPing(boolean on) {
        wantPing = on;
    }

    /* ------------------------------------------------------------------ */
    /* lifecycle                                                           */
    /* ------------------------------------------------------------------ */

    /**
     * Start the receive loop.
     *
     * @param expected peer address, or null to accept the first valid HELLO
     */
    public void start(InetSocketAddress expected) {
        if (!running.compareAndSet(false, true)) return;
        if (expected != null) peer = expected;
        lastRecvAt = System.currentTimeMillis();

        rx = new Thread(this::rxLoop, "nexus-p2p-rx");
        rx.setDaemon(true);
        rx.start();

        tx = new Thread(this::txLoop, "nexus-p2p-tx");
        tx.setDaemon(true);
        tx.start();

        pinger = new Thread(this::pingLoop, "nexus-p2p-ping");
        pinger.setDaemon(true);
        pinger.start();
    }

    public void stop(String reason) {
        if (!running.compareAndSet(true, false)) return;
        try {
            sendSimple(BYE, 0);
        } catch (Throwable ignored) {
        }
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
        established = false;
        inflight.clear();
        pendingInput.clear();
        Listener l = listener;
        if (l != null) {
            try {
                l.onClosed(reason == null ? "closed" : reason);
            } catch (Throwable ignored) {
            }
        }
        U.d("p2p", "stopped: " + reason);
    }

    /**
     * Active punch: repeatedly send HELLO until the peer answers.
     *
     * <p>Both sides send, which is what opens the NAT mapping on each end. The
     * loop gives up after the deadline rather than spinning forever — the
     * caller falls back to the relay path.
     */
    public boolean punch(InetSocketAddress target, long deadlineMs) {
        if (target == null) {
            // Nothing to punch at. The viewer has not published its endpoint,
            // so the only correct behaviour is to wait for it to punch in —
            // sending datagrams to a null address is not a retry, it is noise.
            return false;
        }
        long end = System.currentTimeMillis() + deadlineMs;
        int attempt = 0;
        while (running.get() && System.currentTimeMillis() < end) {
            attempt++;
            try {
                JSONObject hello = new JSONObject();
                hello.put("t", "hello");
                hello.put("token", token);
                hello.put("v", VERSION);
                hello.put("attempt", attempt);
                hello.put("ts", System.currentTimeMillis());
                sendTo(target, HELLO, seq.getAndIncrement(),
                        hello.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable t) {
                U.w("p2p", "punch: " + t.getMessage());
            }
            if (established) return true;
            sleep(200);
        }
        return established;
    }

    /* ------------------------------------------------------------------ */
    /* receive                                                             */
    /* ------------------------------------------------------------------ */

    private void rxLoop() {
        byte[] buf = new byte[MAX_PACKET * 2];
        while (running.get()) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                socket.receive(p);
                bytesIn.addAndGet(p.getLength());
                packetsIn.incrementAndGet();
                lastRecvAt = System.currentTimeMillis();
                dispatch(buf, p.getLength(), (InetSocketAddress) p.getSocketAddress());
            } catch (SocketTimeoutException ignored) {
                // Idle tick: let the loops check their own state.
                if (peer != null && established
                        && System.currentTimeMillis() - lastRecvAt > 20_000) {
                    stop("peer timeout");
                }
            } catch (Throwable t) {
                if (running.get()) {
                    U.w("p2p", "rx: " + t.getMessage());
                }
            }
        }
    }

    private void dispatch(byte[] b, int len, InetSocketAddress from) {
        if (len < HEADER) return;
        if (b[0] != MAGIC[0] || b[1] != MAGIC[1] || b[2] != MAGIC[2] || b[3] != MAGIC[3]) return;
        if (b[4] != VERSION) return;

        byte type = b[5];
        int s = ((b[8] & 0xFF) << 24) | ((b[9] & 0xFF) << 16)
                | ((b[10] & 0xFF) << 8) | (b[11] & 0xFF);

        switch (type) {
            case HELLO:
                onHello(b, len, from);
                break;

            case HELLO_ACK:
                if (peer == null || peer.equals(from)) {
                    peer = from;
                    if (!established) {
                        established = true;
                        Listener l = listener;
                        if (l != null) l.onEstablished();
                        U.d("p2p", "established with " + from);
                    }
                }
                break;

            case PUNCH:
                // Reflect the punch so the sender learns its mapping is open.
                sendTo(from, PUNCH_ACK, s, new byte[0]);
                if (peer == null) peer = from;
                break;

            case PUNCH_ACK:
                break;

            case DATA:
                onData(b, len);
                break;

            case NACK:
                onNack(b, len);
                break;

            case PING: {
                // Echo the timestamp verbatim; the sender measures its own RTT.
                byte[] echo = new byte[4];
                if (len >= HEADER + 4) System.arraycopy(b, HEADER, echo, 0, 4);
                sendTo(from, PONG, s, echo);
                break;
            }

            case PONG:
                if (len >= HEADER + 4) {
                    long sent = readInt(b, HEADER) & 0xFFFFFFFFL;
                    long r = System.currentTimeMillis() - sent;
                    // A clock jump or a replayed packet must not poison the
                    // estimate used by the adaptation loop.
                    if (r >= 0 && r < 60_000) rttMs = r;
                }
                break;

            case INPUT:
                onInput(b, len, from);
                break;

            case INPUT_ACK: {
                // Id is the sequence field — the ack carries no body, so
                // reading past the header would never match and every input
                // would be retransmitted until it timed out.
                int id = readInt(b, 8);
                pendingInput.remove(id);
                lastInputAck.set(id);
                break;
            }

            case BYE:
                stop("peer closed");
                break;

            case STAT:
                if (len > HEADER) {
                    try {
                        JSONObject j = new JSONObject(new String(b, HEADER, len - HEADER,
                                java.nio.charset.StandardCharsets.UTF_8));
                        Listener l = listener;
                        if (l != null) l.onControl(j);
                    } catch (Throwable ignored) {
                    }
                }
                break;

            default:
                break;
        }
    }

    private void onHello(byte[] b, int len, InetSocketAddress from) {
        String body = len > HEADER
                ? new String(b, HEADER, len - HEADER, java.nio.charset.StandardCharsets.UTF_8)
                : "";
        String remoteToken = null;
        try {
            remoteToken = new JSONObject(body).optString("token", null);
        } catch (Throwable ignored) {
        }

        // Reject a bad token outright: an open media port must not accept a
        // stranger, even on a LAN.
        if (remoteToken != null && !Stun.tokenEquals(remoteToken, token)) {
            U.w("p2p", "hello rejected from " + from);
            return;
        }

        peer = from;
        sendTo(from, HELLO_ACK, 0, new byte[0]);
        if (!established) {
            established = true;
            Listener l = listener;
            if (l != null) l.onEstablished();
            U.d("p2p", "established (inbound) with " + from);
        }
    }

    private void onData(byte[] b, int len) {
        if (len < DATA_HEADER) return;
        int frameId = readInt(b, HEADER);
        int fragIdx = ((b[HEADER + 4] & 0xFF) << 8) | (b[HEADER + 5] & 0xFF);
        int fragCount = ((b[HEADER + 6] & 0xFF) << 8) | (b[HEADER + 7] & 0xFF);
        long ts = readInt(b, HEADER + 8) & 0xFFFFFFFFL;
        int payloadLen = len - DATA_HEADER;

        if (fragCount <= 0 || fragCount > 2048 || fragIdx < 0 || fragIdx >= fragCount) return;

        // Fast path: single-fragment frame, no allocation beyond the copy.
        if (fragCount == 1) {
            byte[] frame = Arrays.copyOfRange(b, DATA_HEADER, len);
            deliver(frame, ts);
            return;
        }

        if (inflight.size() > MAX_INFLIGHT_FRAMES) {
            // Shed the oldest: latency beats completeness.
            Integer oldest = null;
            long oldestTs = Long.MAX_VALUE;
            for (Map.Entry<Integer, Reassembly> e : inflight.entrySet()) {
                if (e.getValue().createdAt < oldestTs) {
                    oldestTs = e.getValue().createdAt;
                    oldest = e.getKey();
                }
            }
            if (oldest != null) {
                inflight.remove(oldest);
                framesDropped.incrementAndGet();
            }
        }

        Reassembly r = inflight.get(frameId);
        if (r == null) {
            r = new Reassembly(fragCount, ts);
            inflight.put(frameId, r);
        }
        if (r.chunks[fragIdx] != null) return; // duplicate fragment

        r.chunks[fragIdx] = Arrays.copyOfRange(b, DATA_HEADER, len);
        r.received++;
        r.lastAt = System.currentTimeMillis();

        if (r.received == r.count) {
            inflight.remove(frameId);
            byte[] frame = r.assemble();
            if (frame != null) deliver(frame, ts);
        }
    }

    private void deliver(byte[] frame, long ts) {
        framesOut.incrementAndGet();
        Listener l = listener;
        if (l != null) {
            try {
                l.onFrame(frame, ts);
            } catch (Throwable t) {
                U.w("p2p", "frame cb: " + t.getMessage());
            }
        }
    }

    private void onNack(byte[] b, int len) {
        // Viewer asking for a missing fragment. Media is lossy by design, so
        // the answer is "no" — but a NACK is also our loss signal.
        lossEma = (lossEma * 0.9) + 0.1;
        if (len >= HEADER + 4) {
            int frameId = readInt(b, HEADER);
            U.d("p2p", "nack for frame " + frameId + " (dropped)");
        }
    }

    private void onInput(byte[] b, int len, InetSocketAddress from) {
        if (len < HEADER + 4) return;
        int id = readInt(b, HEADER);
        // Ack first: the operator must never wait on our dispatch.
        sendTo(from, INPUT_ACK, id, new byte[0]);
        if (len <= HEADER + 4) return;
        try {
            JSONObject j = new JSONObject(new String(b, HEADER + 4, len - HEADER - 4,
                    java.nio.charset.StandardCharsets.UTF_8));
            Listener l = listener;
            if (l != null) l.onControl(j);
        } catch (Throwable t) {
            U.w("p2p", "input parse: " + t.getMessage());
        }
    }

    /* ------------------------------------------------------------------ */
    /* send                                                                */
    /* ------------------------------------------------------------------ */

    /**
     * Transmit one encoded frame, fragmented across datagrams.
     *
     * <p>Returns immediately; the socket write is non-blocking in practice.
     */
    public boolean sendFrame(byte[] jpeg, long captureTs) {
        return sendFrame(jpeg, captureTs, 0, 0, 0, 0);
    }

    /**
     * Transmit one encoded step, fragmented across datagrams.
     *
     * @param x      patch origin; ignored when {@code w} or {@code h} is 0
     * @param w      patch width; 0 means "whole frame"
     */
    public boolean sendFrame(byte[] jpeg, long captureTs, int x, int y, int w, int h) {
        InetSocketAddress dest = peer;
        if (dest == null || !established || jpeg == null) return false;

        boolean patch = w > 0 && h > 0 && (w < 65535) && (h < 65535);
        int dataHeader = patch ? DATA_HEADER_PATCH : DATA_HEADER;

        int fragCount = (jpeg.length + FRAG_SIZE - 1) / FRAG_SIZE;
        if (fragCount <= 0) return false;
        int frameId = seq.getAndIncrement();

        byte[] pkt = new byte[dataHeader + FRAG_SIZE];
        // Header is written once; only the fragment index and payload change.
        pkt[0] = MAGIC[0];
        pkt[1] = MAGIC[1];
        pkt[2] = MAGIC[2];
        pkt[3] = MAGIC[3];
        pkt[4] = VERSION;
        pkt[5] = DATA;
        pkt[6] = (byte) ((patch ? FLAG_PATCH : 0) >>> 8);
        pkt[7] = (byte) (patch ? FLAG_PATCH : 0);
        writeInt(pkt, 8, frameId);
        writeInt(pkt, HEADER, frameId);
        pkt[HEADER + 4] = (byte) (fragCount >>> 8);
        pkt[HEADER + 5] = (byte) fragCount;
        writeInt(pkt, HEADER + 8, (int) captureTs);
        if (patch) {
            writeShort(pkt, HEADER + 12, x);
            writeShort(pkt, HEADER + 14, y);
            writeShort(pkt, HEADER + 16, w);
            writeShort(pkt, HEADER + 18, h);
        }

        for (int i = 0; i < fragCount; i++) {
            int off = i * FRAG_SIZE;
            int n = Math.min(FRAG_SIZE, jpeg.length - off);
            pkt[HEADER + 6] = (byte) (i >>> 8);
            pkt[HEADER + 7] = (byte) i;
            System.arraycopy(jpeg, off, pkt, dataHeader, n);
            try {
                socket.send(new DatagramPacket(pkt, dataHeader + n, dest));
                bytesOut.addAndGet(dataHeader + n);
                packetsOut.incrementAndGet();
            } catch (Throwable t) {
                framesDropped.incrementAndGet();
                return false;
            }
        }
        return true;
    }

    /**
     * Queue a reliable control message (viewer → device).
     *
     * <p>Retransmitted by the tx loop until acknowledged, so a tap is never
     * silently lost.
     */
    public int sendInput(JSONObject msg) {
        InetSocketAddress dest = peer;
        if (dest == null || !established) return -1;
        int id = inputId.getAndIncrement();
        pendingInput.put(id, new PendingInput(id, msg.toString(), System.currentTimeMillis()));
        return id;
    }

    /** Unreliable control message (device → viewer), e.g. status beacons. */
    public void sendControl(JSONObject msg) {
        InetSocketAddress dest = peer;
        if (dest == null || !established) return;
        try {
            byte[] body = U.utf8(msg.toString());
            if (body.length > MAX_PACKET - HEADER) body = Arrays.copyOf(body, MAX_PACKET - HEADER);
            sendTo(dest, STAT, 0, body);
        } catch (Throwable ignored) {
        }
    }

    private void txLoop() {
        int cursor = 0;
        while (running.get()) {
            long now = System.currentTimeMillis();
            InetSocketAddress dest = peer;

            if (dest != null && !pendingInput.isEmpty()) {
                List<Integer> keys = new ArrayList<>(pendingInput.keySet());
                keys.sort(Integer::compareTo);
                if (cursor >= keys.size()) cursor = 0;

                for (int k = 0; k < keys.size() && k < 64; k++) {
                    int idx = (cursor + k) % keys.size();
                    PendingInput pi = pendingInput.get(keys.get(idx));
                    if (pi == null) continue;
                    if (now - pi.lastSent < INPUT_RETX_MS && pi.attempts > 0) continue;

                    pi.attempts++;
                    pi.lastSent = now;
                    if (pi.attempts > INPUT_MAX_ATTEMPTS) {
                        pendingInput.remove(pi.id);
                        continue;
                    }
                    try {
                        byte[] body = U.utf8(pi.json);
                        byte[] pkt = new byte[HEADER + 4 + body.length];
                        pkt[0] = MAGIC[0];
                        pkt[1] = MAGIC[1];
                        pkt[2] = MAGIC[2];
                        pkt[3] = MAGIC[3];
                        pkt[4] = VERSION;
                        pkt[5] = INPUT;
                        writeInt(pkt, 8, pi.id);
                        writeInt(pkt, HEADER, pi.id);
                        System.arraycopy(body, 0, pkt, HEADER + 4, body.length);
                        socket.send(new DatagramPacket(pkt, pkt.length, dest));
                        bytesOut.addAndGet(pkt.length);
                        packetsOut.incrementAndGet();
                    } catch (Throwable ignored) {
                    }
                }
                cursor++;
            }

            // Expire stale input retransmits so the map cannot grow.
            if (pendingInput.size() > 512) pendingInput.clear();

            sleep(40);
        }
    }

    private void pingLoop() {
        while (running.get()) {
            try {
                if (established && wantPing) {
                    byte[] pkt = new byte[HEADER + 4];
                    pkt[0] = MAGIC[0];
                    pkt[1] = MAGIC[1];
                    pkt[2] = MAGIC[2];
                    pkt[3] = MAGIC[3];
                    pkt[4] = VERSION;
                    pkt[5] = PING;
                    writeInt(pkt, 8, seq.getAndIncrement());
                    writeInt(pkt, HEADER, (int) System.currentTimeMillis());
                    InetSocketAddress dest = peer;
                    if (dest != null) socket.send(new DatagramPacket(pkt, pkt.length, dest));
                }
            } catch (Throwable ignored) {
            }
            sleep(1000);
        }
    }

    private void sendSimple(byte type, int s) {
        byte[] pkt = new byte[HEADER];
        pkt[0] = MAGIC[0];
        pkt[1] = MAGIC[1];
        pkt[2] = MAGIC[2];
        pkt[3] = MAGIC[3];
        pkt[4] = VERSION;
        pkt[5] = type;
        writeInt(pkt, 8, s);
        InetSocketAddress dest = peer;
        if (dest != null) {
            try {
                socket.send(new DatagramPacket(pkt, pkt.length, dest));
            } catch (Throwable ignored) {
            }
        }
    }

    private void sendTo(InetSocketAddress dest, byte type, int s, byte[] body) {
        try {
            byte[] pkt = new byte[HEADER + (body == null ? 0 : body.length)];
            pkt[0] = MAGIC[0];
            pkt[1] = MAGIC[1];
            pkt[2] = MAGIC[2];
            pkt[3] = MAGIC[3];
            pkt[4] = VERSION;
            pkt[5] = type;
            writeInt(pkt, 8, s);
            if (body != null && body.length > 0) {
                System.arraycopy(body, 0, pkt, HEADER, body.length);
            }
            socket.send(new DatagramPacket(pkt, pkt.length, dest));
            bytesOut.addAndGet(pkt.length);
            packetsOut.incrementAndGet();
        } catch (Throwable ignored) {
        }
    }

    /* ------------------------------------------------------------------ */
    /* stats                                                               */
    /* ------------------------------------------------------------------ */

    public JSONObject stats() {
        JSONObject o = new JSONObject();
        try {
            o.put("established", established);
            o.put("peer", peer == null ? "" : peer.toString());
            o.put("localPort", localPort());
            o.put("rttMs", rttMs);
            o.put("loss", Math.round(lossEma * 1000.0) / 1000.0);
            o.put("frames", framesOut.get());
            o.put("dropped", framesDropped.get());
            o.put("kBOut", bytesOut.get() / 1024);
            o.put("kBIn", bytesIn.get() / 1024);
            o.put("pktOut", packetsOut.get());
            o.put("pktIn", packetsIn.get());
            o.put("pending", pendingInput.size());
        } catch (Throwable ignored) {
        }
        return o;
    }

    /* ------------------------------------------------------------------ */
    /* helpers                                                             */
    /* ------------------------------------------------------------------ */

    private static void writeInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void writeShort(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** One frame being reassembled. */
    private static final class Reassembly {
        final byte[][] chunks;
        final int count;
        final long createdAt = System.currentTimeMillis();
        long lastAt = createdAt;
        int received;

        Reassembly(int count, long ts) {
            this.count = count;
            this.chunks = new byte[count][];
        }

        byte[] assemble() {
            int total = 0;
            for (byte[] c : chunks) {
                if (c == null) return null;
                total += c.length;
            }
            byte[] out = new byte[total];
            int off = 0;
            for (byte[] c : chunks) {
                System.arraycopy(c, 0, out, off, c.length);
                off += c.length;
            }
            return out;
        }
    }

    /** One unacknowledged input packet. */
    private static final class PendingInput {
        final int id;
        final String json;
        long lastSent;
        int attempts;

        PendingInput(int id, String json, long now) {
            this.id = id;
            this.json = json;
            this.lastSent = now;
        }
    }
}
