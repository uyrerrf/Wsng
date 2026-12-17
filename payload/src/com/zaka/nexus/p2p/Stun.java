package com.zaka.nexus.p2p;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal STUN client (RFC 5389).
 *
 * Purpose: discover the public UDP endpoint the device is reachable on, so a
 * viewer can be told where to aim. That is the whole NAT-traversal story for
 * this transport — one binding request, one answer, and the mapping is known.
 *
 * Deliberately not a full ICE stack: no TURN, no trickle, no DTLS. Those buy
 * interoperability we do not need (both peers are ours) at a cost of megabytes
 * and a C++ dependency, which is exactly what a 600 KB APK cannot afford.
 *
 * Several servers are queried because a single one gives a single view of the
 * NAT. Comparing the mappings across servers is what reveals a symmetric NAT,
 * and that is what decides whether hole punching is even worth attempting.
 */
public final class Stun {

    private static final int MAGIC_COOKIE = 0x2112A442;
    private static final int BINDING_REQUEST = 0x0001;
    private static final int BINDING_SUCCESS = 0x0101;

    private static final int ATTR_MAPPED_ADDRESS = 0x0001;
    private static final int ATTR_XOR_MAPPED_ADDRESS = 0x0020;
    private static final int ATTR_RESPONSE_ORIGIN = 0x802B;

    /** Servers that are generally reachable from mobile networks. */
    private static final String[][] SERVERS = {
            {"stun.l.google.com", "19302"},
            {"stun1.l.google.com", "19302"},
            {"stun.cloudflare.com", "3478"},
            {"stun.voip.blackberry.com", "3478"},
    };

    private static final SecureRandom RND = new SecureRandom();

    private Stun() {
    }

    /** Result of a discovery pass. */
    public static final class Mapping {
        /** Public IP as reported by the servers, or null when nothing answered. */
        public String publicIp;
        /** Public UDP port, or 0. */
        public int publicPort;
        /** Local UDP port actually bound. */
        public int localPort;
        /** Distinct public endpoints seen; >1 means symmetric NAT. */
        public int distinctEndpoints;
        /** True when a mapping was obtained and is stable across servers. */
        public boolean coneNat;
        /** Which server answered first (for diagnostics). */
        public String via = "";
        /** Round-trip to the first responding server, ms. */
        public long rttMs;

        public boolean ok() {
            return publicIp != null && publicPort > 0;
        }

        public String endpoint() {
            return publicIp + ":" + publicPort;
        }

        @Override
        public String toString() {
            return "mapping=" + (ok() ? endpoint() : "none")
                    + " local=" + localPort
                    + " distinct=" + distinctEndpoints
                    + " cone=" + coneNat
                    + " via=" + via
                    + " rtt=" + rttMs + "ms";
        }
    }

    /**
     * Discover the public mapping for the given socket.
     *
     * <p>Uses the socket that will carry the media, so the NAT mapping learned
     * here is the same one the viewer will punch through. Querying a different
     * socket would produce a different mapping and be useless.
     */
    public static Mapping discover(DatagramSocket socket, int perServerTimeoutMs) {
        Mapping m = new Mapping();
        if (socket == null) return m;
        m.localPort = socket.getLocalPort();

        List<String> endpoints = new ArrayList<>();

        for (String[] server : SERVERS) {
            try {
                long t0 = System.nanoTime();
                InetAddress addr = InetAddress.getByName(server[0]);
                int port = Integer.parseInt(server[1]);

                byte[] req = bindingRequest();
                socket.setSoTimeout(Math.max(300, perServerTimeoutMs));
                socket.send(new DatagramPacket(req, req.length, new InetSocketAddress(addr, port)));

                byte[] buf = new byte[512];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                socket.receive(resp);

                String ipPort = parseBindingSuccess(buf, resp.getLength(), addr.getAddress());
                if (ipPort == null) continue;

                long rtt = (System.nanoTime() - t0) / 1_000_000L;

                if (m.publicIp == null) {
                    int c = ipPort.lastIndexOf(':');
                    m.publicIp = ipPort.substring(0, c);
                    m.publicPort = Integer.parseInt(ipPort.substring(c + 1));
                    m.via = server[0];
                    m.rttMs = rtt;
                } else if (!endpoints.contains(ipPort)) {
                    // A different server seeing a different port means the NAT
                    // allocates per destination: punching will not work.
                }
                if (!endpoints.contains(ipPort)) endpoints.add(ipPort);

                // Two distinct mappings is enough to classify.
                if (endpoints.size() > 1) break;
            } catch (Throwable ignored) {
                // Server unreachable or blocked; the next one may answer.
            }
        }

        m.distinctEndpoints = endpoints.size();
        m.coneNat = m.ok() && endpoints.size() <= 1;
        return m;
    }

    private static byte[] bindingRequest() {
        byte[] b = new byte[20];
        b[0] = 0;
        b[1] = (byte) BINDING_REQUEST;           // type
        b[2] = 0;
        b[3] = 0;                                 // length (no attributes)
        b[4] = (byte) (MAGIC_COOKIE >>> 24);
        b[5] = (byte) (MAGIC_COOKIE >>> 16);
        b[6] = (byte) (MAGIC_COOKIE >>> 8);
        b[7] = (byte) MAGIC_COOKIE;
        for (int i = 8; i < 20; i++) b[i] = (byte) RND.nextInt(256); // transaction id
        return b;
    }

    /** @return "ip:port" or null when the packet is not a valid success reply. */
    private static String parseBindingSuccess(byte[] buf, int len, byte[] from) {
        if (len < 20) return null;
        int type = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
        if (type != BINDING_SUCCESS) return null;
        int magic = ((buf[4] & 0xFF) << 24) | ((buf[5] & 0xFF) << 16)
                | ((buf[6] & 0xFF) << 8) | (buf[7] & 0xFF);
        if (magic != MAGIC_COOKIE) return null;

        int pos = 20;
        while (pos + 4 <= len) {
            int attrType = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
            int attrLen = ((buf[pos + 2] & 0xFF) << 8) | (buf[pos + 3] & 0xFF);
            int valPos = pos + 4;
            if (valPos + attrLen > len) break;

            if (attrType == ATTR_XOR_MAPPED_ADDRESS || attrType == ATTR_MAPPED_ADDRESS) {
                if (attrLen >= 8) {
                    int fam = buf[valPos + 1] & 0xFF;
                    if (fam == 0x01) {
                        int port = ((buf[valPos + 2] & 0xFF) << 8) | (buf[valPos + 3] & 0xFF);
                        byte[] ip = new byte[4];
                        for (int i = 0; i < 4; i++) ip[i] = buf[valPos + 4 + i];

                        if (attrType == ATTR_XOR_MAPPED_ADDRESS) {
                            port ^= (MAGIC_COOKIE >>> 16);
                            ip[0] ^= (byte) (MAGIC_COOKIE >>> 24);
                            ip[1] ^= (byte) (MAGIC_COOKIE >>> 16);
                            ip[2] ^= (byte) (MAGIC_COOKIE >>> 8);
                            ip[3] ^= (byte) MAGIC_COOKIE;
                        }
                        try {
                            return InetAddress.getByAddress(ip).getHostAddress() + ":" + (port & 0xFFFF);
                        } catch (Throwable ignored) {
                            return null;
                        }
                    }
                }
            }
            pos = valPos + ((attrLen + 3) & ~3);
        }
        return null;
    }

    /** Parse "ip:port" into a socket address, or null. */
    public static InetSocketAddress parseEndpoint(String s) {
        if (s == null) return null;
        s = s.trim();
        int c = s.lastIndexOf(':');
        if (c <= 0) return null;
        try {
            String host = s.substring(0, c);
            int port = Integer.parseInt(s.substring(c + 1).trim());
            if (port <= 0 || port > 65535) return null;
            return new InetSocketAddress(InetAddress.getByName(host), port);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Build a signed keepalive token: random 8 bytes, hex. */
    public static String newToken() {
        byte[] b = new byte[8];
        RND.nextBytes(b);
        return hex(b);
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xF, 16))
                .append(Character.forDigit(x & 0xF, 16));
        return sb.toString();
    }

    /** Constant-time comparison for tokens. */
    public static boolean tokenEquals(String a, String b) {
        if (a == null || b == null) return false;
        if (a.length() != b.length()) return false;
        int r = 0;
        for (int i = 0; i < a.length(); i++) r |= a.charAt(i) ^ b.charAt(i);
        return r == 0;
    }

    static byte[] u32(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }
}
