package com.zaka.nexus.util;

import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.zip.CRC32;

/** Small shared helpers. No Android UI dependencies so this stays unit-testable. */
public final class U {

    private static final String TAG = "nexus";
    private static volatile boolean verbose = true;

    private U() {
    }

    public static void setVerbose(boolean v) {
        verbose = v;
    }

    /* ---------------- logging ---------------- */

    public static void d(String msg) {
        if (verbose) Log.d(TAG, msg);
    }

    public static void d(String scope, String msg) {
        if (verbose) Log.d(TAG, "[" + scope + "] " + msg);
    }

    public static void w(String scope, String msg) {
        Log.w(TAG, "[" + scope + "] " + msg);
    }

    public static void e(String scope, String msg, Throwable t) {
        Log.e(TAG, "[" + scope + "] " + msg, t);
    }

    /* ---------------- io ---------------- */

    public static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    public static byte[] readAll(InputStream in, int cap) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[16 * 1024];
        int n;
        int total = 0;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (cap > 0 && total > cap) throw new IOException("stream exceeds " + cap + " bytes");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    public static byte[] readFile(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            return readAll(in, 64 * 1024 * 1024);
        } finally {
            closeQuietly(in);
        }
    }

    /** Write via temp file + rename so a killed process never leaves a torn file. */
    public static void writeAtomic(File target, byte[] data) throws IOException {
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) throw new IOException("mkdirs " + dir);
        File tmp = new File(target.getPath() + ".part");
        OutputStream out = new FileOutputStream(tmp);
        try {
            out.write(data);
            out.flush();
            ((FileOutputStream) out).getFD().sync();
        } finally {
            closeQuietly(out);
        }
        if (target.exists() && !target.delete()) throw new IOException("stale target " + target);
        if (!tmp.renameTo(target)) throw new IOException("rename failed " + tmp);
    }

    /* ---------------- encoding ---------------- */

    public static String b64(byte[] data) {
        return Base64.encodeToString(data, Base64.NO_WRAP);
    }

    public static byte[] unb64(String s) {
        return Base64.decode(s, Base64.NO_WRAP);
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16));
            sb.append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    public static String sha256Hex(byte[] b) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return hex(md.digest(b));
        } catch (Exception e) {
            return "";
        }
    }

    public static long crc32(byte[] data, int off, int len) {
        CRC32 c = new CRC32();
        c.update(data, off, len);
        return c.getValue();
    }

    public static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        return b;
    }

    public static String utf8(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /* ---------------- misc ---------------- */

    public static String humanBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / 1048576.0);
        return String.format("%.2f GB", bytes / 1073741824.0);
    }

    /** Clamp helper. */
    public static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
