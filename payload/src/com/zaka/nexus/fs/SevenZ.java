package com.zaka.nexus.fs;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Streaming .7z writer (7z container, Deflate coder).
 *
 * Why hand-rolled: the payload ships without third-party libraries, and no
 * Android API can produce a 7z archive. Layout follows 7zFormat.txt:
 *
 *   [signature header 32B][packed streams][next header]
 *
 * Each file becomes its own folder with a single Deflate coder, which keeps
 * the header simple and lets us stream without a second pass over the data.
 * Empty files and directories are encoded through kEmptyStream/kEmptyFile.
 */
public final class SevenZ {

    private static final byte[] MAGIC = {'7', 'z', (byte) 0xBC, (byte) 0xAF, (byte) 0x27, (byte) 0x1C};

    private static final int kEnd = 0x00;
    private static final int kHeader = 0x01;
    private static final int kMainStreamsInfo = 0x04;
    private static final int kFilesInfo = 0x05;
    private static final int kPackInfo = 0x06;
    private static final int kUnPackInfo = 0x07;
    private static final int kSubStreamsInfo = 0x08;
    private static final int kSize = 0x09;
    private static final int kCRC = 0x0A;
    private static final int kFolder = 0x0B;
    private static final int kCodersUnPackSize = 0x0C;
    private static final int kNumUnPackStream = 0x0D;
    private static final int kEmptyStream = 0x0E;
    private static final int kEmptyFile = 0x0F;
    private static final int kName = 0x11;
    private static final int kMTime = 0x14;
    private static final int kWinAttributes = 0x15;
    private static final int kDummy = 0x19;
    private static final int kPackPos = 0x09;
    private static final int kNumPackStreams = 0x0B;

    /** Deflate method id inside a 7z coder descriptor. */
    private static final byte[] CODER_DEFLATE = {0x04, 0x01, 0x08};

    /** 7-Zip's 7z Deflate coder works on raw deflate streams (no zlib wrapper). */
    private static final boolean RAW_DEFLATE = true;

    public static final class Entry {
        public final String path;
        public final File file;
        public final boolean dir;
        public final long mtime;

        public Entry(String path, File file, boolean dir, long mtime) {
            this.path = path;
            this.file = file;
            this.dir = dir;
            this.mtime = mtime;
        }
    }

    public static final class Stats {
        public long files;
        public long dirs;
        public long bytesIn;
        public long bytesOut;
    }

    private SevenZ() {
    }

    /* ------------------------------------------------------------------ */

    public static Stats write(File target, List<Entry> entries) throws IOException {
        Stats stats = new Stats();
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }

        RandomAccessFile raf = new RandomAccessFile(target, "rw");
        try {
            raf.setLength(0);
            raf.write(new byte[32]); // signature header, patched at the end

            List<Long> packSizes = new ArrayList<>();
            List<Long> crate = new ArrayList<>();      // crc of uncompressed per folder
            List<Long> unpackSizes = new ArrayList<>();
            List<Integer> streamIndexForEntry = new ArrayList<>();
            long packPos = 0;

            byte[] inBuf = new byte[64 * 1024];
            byte[] outBuf = new byte[64 * 1024];
            for (Entry e : entries) {
                if (e.dir) {
                    streamIndexForEntry.add(-1);
                    stats.dirs++;
                    continue;
                }
                if (e.file == null || !e.file.isFile() || e.file.length() == 0) {
                    streamIndexForEntry.add(-1);
                    stats.files++;
                    continue;
                }

                long startPos = raf.getFilePointer();
                Deflater def = new Deflater(6, RAW_DEFLATE);
                CRC32 crc = new CRC32();
                long total = 0;
                InputStream in = new java.io.FileInputStream(e.file);
                try {
                    int n;
                    while ((n = in.read(inBuf)) > 0) {
                        crc.update(inBuf, 0, n);
                        total += n;
                        def.setInput(inBuf, 0, n);
                        while (!def.needsInput()) {
                            int c = def.deflate(outBuf, 0, outBuf.length);
                            if (c > 0) raf.write(outBuf, 0, c);
                        }
                    }
                    def.finish();
                    while (!def.finished()) {
                        int c = def.deflate(outBuf, 0, outBuf.length);
                        if (c > 0) raf.write(outBuf, 0, c);
                    }
                } finally {
                    def.end();
                    in.close();
                }

                long packed = raf.getFilePointer() - startPos;
                packSizes.add(packed);
                crate.add(crc.getValue());
                unpackSizes.add(total);
                packPos += packed;
                streamIndexForEntry.add(packSizes.size() - 1);

                stats.files++;
                stats.bytesIn += total;
                stats.bytesOut += packed;
            }

            byte[] header = buildHeader(entries, streamIndexForEntry, packSizes, unpackSizes, crate);
            long headerPos = raf.getFilePointer();
            raf.write(header);

            // Start header: offset/size relative to the end of the signature header.
            long nextHeaderOffset = headerPos - 32;
            long nextHeaderSize = header.length;

            byte[] start = new byte[20];
            putLongLE(start, 0, nextHeaderOffset);
            putLongLE(start, 8, nextHeaderSize);
            long hcrc = crc32(header, 0, header.length);
            putIntLE(start, 16, (int) hcrc);

            raf.seek(8);
            raf.write(intLE((int) crc32(start, 0, 20)));
            raf.write(start);

            raf.seek(0);
            raf.write(MAGIC);
            raf.write(0);  // major
            raf.write(4);  // minor
            // bytes 8..11 already hold StartHeaderCRC from the seek above

        } finally {
            raf.close();
        }
        return stats;
    }

    /* ------------------------------------------------------------------ */
    /* header                                                              */
    /* ------------------------------------------------------------------ */

    private static byte[] buildHeader(List<Entry> entries, List<Integer> streamIndex,
                                      List<Long> packSizes, List<Long> unpackSizes,
                                      List<Long> crate) throws IOException {
        Out o = new Out();

        o.write(kHeader);

        boolean anyStream = !packSizes.isEmpty();
        if (anyStream) {
            o.write(kMainStreamsInfo);

            // PackInfo: packPos and numPackStreams are bare numbers (no IDs).
            o.write(kPackInfo);
            o.number(0); // packed streams start right after the signature header
            o.number(packSizes.size());
            o.write(kSize);
            for (long s : packSizes) o.number(s);
            o.write(kEnd);

            // UnPackInfo
            o.write(kUnPackInfo);
            o.write(kFolder);
            o.number(packSizes.size());
            o.write(0); // external = false
            for (int i = 0; i < packSizes.size(); i++) {
                o.number(1);            // one coder in this folder
                o.write(CODER_DEFLATE.length); // flags: idSize, no streams info, no props
                o.write(CODER_DEFLATE);
            }
            o.write(kCodersUnPackSize);
            for (long s : unpackSizes) o.number(s);
            o.write(kCRC);
            o.write(1); // all defined
            for (long c : crate) o.writeLE32(c);
            o.write(kEnd);

            // SubStreamsInfo: defaults (one substream per folder) need no sizes.
            o.write(kSubStreamsInfo);
            o.write(kEnd);

            o.write(kEnd); // end MainStreamsInfo
        }

        // FilesInfo
        o.write(kFilesInfo);
        o.number(entries.size());

        // names
        Out names = new Out();
        names.write(0); // external = false
        for (Entry e : entries) {
            byte[] nb = e.path.replace('\\', '/').getBytes(StandardCharsets.UTF_16LE);
            names.write(nb);
            names.write(0);
            names.write(0);
        }
        o.write(kName);
        o.number(names.size());
        o.write(names.toByteArray());

        // empty stream bit vector
        List<int[]> empty = new ArrayList<>(); // [index]
        List<Boolean> emptyIsFile = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            if (streamIndex.get(i) < 0) {
                empty.add(new int[]{i});
                emptyIsFile.add(!entries.get(i).dir);
            }
        }
        if (!empty.isEmpty()) {
            byte[] bits = new byte[(entries.size() + 7) / 8];
            for (int[] idx : empty) bits[idx[0] >> 3] |= (byte) (0x80 >>> (idx[0] & 7));
            o.write(kEmptyStream);
            o.number(bits.length);
            o.write(bits);

            byte[] fileBits = new byte[(empty.size() + 7) / 8];
            for (int i = 0; i < emptyIsFile.size(); i++) {
                if (emptyIsFile.get(i)) fileBits[i >> 3] |= (byte) (0x80 >>> (i & 7));
            }
            o.write(kEmptyFile);
            o.number(fileBits.length);
            o.write(fileBits);
        }

        // modification times (optional but useful in the operator UI)
        boolean anyTime = false;
        for (Entry e : entries) if (e.mtime > 0) anyTime = true;
        if (anyTime) {
            Out t = new Out();
            t.write(1); // all defined
            t.write(0); // external
            for (Entry e : entries) {
                long ft = e.mtime > 0 ? toFileTime(e.mtime) : 0;
                t.writeLE64(ft);
            }
            o.write(kMTime);
            o.number(t.size());
            o.write(t.toByteArray());
        }

        o.write(kEnd); // end FilesInfo
        o.write(kEnd); // end Header
        return o.toByteArray();
    }

    /** Java millis -> Windows FILETIME (100ns ticks since 1601). */
    private static long toFileTime(long millis) {
        return (millis + 11644473600000L) * 10000L;
    }

    /* ------------------------------------------------------------------ */
    /* primitives                                                          */
    /* ------------------------------------------------------------------ */

    private static final class Out {
        private final java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(4096);

        void write(int v) {
            b.write(v & 0xFF);
        }

        void write(byte[] a) {
            b.write(a, 0, a.length);
        }

        /** 7-Zip variable-length number encoding. */
        void number(long v) {
            if (v < 0) v = 0;
            int extra = 0;
            while (extra < 7 && v >= (1L << (7 + 7L * extra))) extra++;
            if (extra == 0) {
                write((int) v);
                return;
            }
            int prefix = (0xFF << (8 - extra)) & 0xFF;
            write(prefix | (int) ((v >>> (8 * extra)) & 0xFF));
            // 7-Zip emits the remaining bytes least-significant first.
            for (int i = 0; i < extra; i++) {
                write((int) ((v >>> (8 * i)) & 0xFF));
            }
        }

        void writeLE32(long v) {
            write((int) (v & 0xFF));
            write((int) ((v >>> 8) & 0xFF));
            write((int) ((v >>> 16) & 0xFF));
            write((int) ((v >>> 24) & 0xFF));
        }

        void writeLE64(long v) {
            for (int i = 0; i < 8; i++) write((int) ((v >>> (8 * i)) & 0xFF));
        }

        int size() {
            return b.size();
        }

        byte[] toByteArray() {
            return b.toByteArray();
        }
    }

    private static void putLongLE(byte[] a, int off, long v) {
        for (int i = 0; i < 8; i++) a[off + i] = (byte) (v >>> (8 * i));
    }

    private static void putIntLE(byte[] a, int off, int v) {
        for (int i = 0; i < 4; i++) a[off + i] = (byte) (v >>> (8 * i));
    }

    private static byte[] intLE(int v) {
        byte[] a = new byte[4];
        putIntLE(a, 0, v);
        return a;
    }

    private static long crc32(byte[] data, int off, int len) {
        CRC32 c = new CRC32();
        c.update(data, off, len);
        return c.getValue();
    }
}
