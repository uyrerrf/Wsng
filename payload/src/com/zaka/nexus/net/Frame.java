package com.zaka.nexus.net;

import com.zaka.nexus.util.U;

/** Wire framing shared by device, relay and viewer. */
public final class Frame {

    public static final byte JSON = 1;
    public static final byte SCREEN = 2;
    public static final byte FILE = 3;
    public static final byte SHELL = 4;

    private Frame() {
    }

    /**
     * Layout: [type:1][headerLen:int32 BE][header UTF-8][body].
     * A null/empty header is legal for pure binary payloads.
     */
    public static byte[] pack(byte type, String headerJson, byte[] body, int bodyOff, int bodyLen) {
        byte[] h = headerJson == null ? new byte[0] : U.utf8(headerJson);
        int total = 1 + 4 + h.length + bodyLen;
        byte[] out = new byte[total];
        out[0] = type;
        out[1] = (byte) (h.length >>> 24);
        out[2] = (byte) (h.length >>> 16);
        out[3] = (byte) (h.length >>> 8);
        out[4] = (byte) h.length;
        System.arraycopy(h, 0, out, 5, h.length);
        if (body != null && bodyLen > 0) {
            System.arraycopy(body, bodyOff, out, 5 + h.length, bodyLen);
        }
        return out;
    }

    public static byte[] pack(byte type, String headerJson, byte[] body) {
        return pack(type, headerJson, body, 0, body == null ? 0 : body.length);
    }

    public static final class Parsed {
        public final byte type;
        public final String header;
        public final byte[] body;
        public final int bodyOff;
        public final int bodyLen;

        Parsed(byte type, String header, byte[] body, int off, int len) {
            this.type = type;
            this.header = header;
            this.body = body;
            this.bodyOff = off;
            this.bodyLen = len;
        }
    }

    /** Returns null when the frame is malformed. */
    public static Parsed parse(byte[] data) {
        if (data == null || data.length < 5) return null;
        int hLen = ((data[1] & 0xFF) << 24) | ((data[2] & 0xFF) << 16)
                | ((data[3] & 0xFF) << 8) | (data[4] & 0xFF);
        if (hLen < 0 || 5 + hLen > data.length) return null;
        String header = hLen == 0 ? "" : new String(data, 5, hLen, java.nio.charset.StandardCharsets.UTF_8);
        return new Parsed(data[0], header, data, 5 + hLen, data.length - 5 - hLen);
    }
}
