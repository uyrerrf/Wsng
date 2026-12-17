package com.zaka.nexus.rpc.handlers;

import com.zaka.nexus.App;
import com.zaka.nexus.fs.FileBrowser;
import com.zaka.nexus.net.Frame;
import com.zaka.nexus.rpc.Ctx;
import com.zaka.nexus.rpc.Router;
import com.zaka.nexus.util.U;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * File browsing and transfer.
 *
 * Downloads stream as FILE frames with an xid so the viewer can write to disk
 * as data arrives. Uploads use a session keyed by xid: begin -> binary chunks
 * -> end, with strict sequential offsets so a reordered chunk can never
 * corrupt the target file.
 */
public final class FsH {

    public static final int CHUNK = 128 * 1024;

    private static final Map<String, Upload> UPLOADS = new ConcurrentHashMap<>();

    private FsH() {
    }

    private static final class Upload {
        RandomAccessFile raf;
        File target;
        long expected = -1;
        long written;
        long startedAt = System.currentTimeMillis();
    }

    public static void register(Router r) {
        r.on("fs.roots", (Ctx c) -> c.ok(new JSONObject().put("roots", FileBrowser.roots())));

        r.on("fs.list", (Ctx c) -> c.ok(FileBrowser.list(c.str("path", "/sdcard"), c.b("hidden", false))));

        r.on("fs.stat", (Ctx c) -> c.ok(FileBrowser.stat(c.str("path", ""))));

        r.on("fs.download", Router.IO, (Ctx c) -> {
            String path = c.str("path");
            File f = new File(path);
            if (!f.isFile() || !f.canRead()) {
                c.fail("cannot read " + path);
                return;
            }
            String xid = UUID.randomUUID().toString();
            long total = f.length();
            long off = c.l("offset", 0);
            if (off < 0 || off > total) off = 0;

            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                raf.seek(off);
                byte[] buf = new byte[CHUNK];
                int n;
                while (off < total && (n = raf.read(buf)) > 0) {
                    JSONObject h = new JSONObject();
                    h.put("xid", xid);
                    h.put("off", off);
                    h.put("path", path);
                    boolean last = off + n >= total;
                    h.put("eof", last);
                    if (!c.sendFrame(Frame.FILE, h.toString(), buf, 0, n)) {
                        c.fail("link lost during transfer");
                        return;
                    }
                    off += n;
                    if (c.isCancelled()) {
                        c.fail("cancelled");
                        return;
                    }
                }
            } finally {
                U.closeQuietly(raf);
            }

            JSONObject o = new JSONObject();
            o.put("xid", xid);
            o.put("path", path);
            o.put("size", total);
            o.put("bytes", off);
            c.ok(o);
        });

        r.on("fs.upload.begin", Router.IO, (Ctx c) -> {
            String path = c.str("path");
            long size = c.l("size", -1);
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                c.fail("cannot create parent directory");
                return;
            }
            if (f.exists() && !c.b("overwrite", true)) {
                c.fail("target exists");
                return;
            }
            Upload up = new Upload();
            up.target = f;
            up.expected = size;
            up.raf = new RandomAccessFile(f, "rw");
            up.raf.setLength(0);
            String xid = UUID.randomUUID().toString();
            UPLOADS.put(xid, up);

            JSONObject o = new JSONObject();
            o.put("xid", xid);
            o.put("chunk", CHUNK);
            c.ok(o);
        });

        r.on("fs.upload.end", Router.IO, (Ctx c) -> {
            String xid = c.str("xid");
            Upload up = UPLOADS.remove(xid);
            if (up == null) {
                c.fail("unknown upload");
                return;
            }
            try {
                if (up.expected >= 0 && up.written < up.expected) {
                    c.fail("incomplete: " + up.written + "/" + up.expected);
                    return;
                }
                U.closeQuietly(up.raf);
                JSONObject o = new JSONObject();
                o.put("path", up.target.getAbsolutePath());
                o.put("size", up.target.length());
                o.put("ms", System.currentTimeMillis() - up.startedAt);
                c.ok(o);
            } finally {
                U.closeQuietly(up.raf);
            }
        });

        r.on("fs.delete", Router.IO, (Ctx c) -> {
            JSONArray paths = c.args.optJSONArray("paths");
            List<String> list = new ArrayList<>();
            if (paths != null) for (int i = 0; i < paths.length(); i++) list.add(paths.optString(i));
            if (list.isEmpty() && c.args.has("path")) list.add(c.str("path"));

            JSONArray removed = new JSONArray();
            JSONArray failed = new JSONArray();
            for (String p : list) {
                boolean ok = FileBrowser.deleteRecursive(new File(p));
                if (ok) removed.put(p);
                else failed.put(p);
            }
            JSONObject o = new JSONObject();
            o.put("removed", removed);
            o.put("failed", failed);
            c.ok(o);
        });

        r.on("fs.mkdir", Router.IO, (Ctx c) -> {
            File f = new File(c.str("path"));
            boolean ok = f.exists() || f.mkdirs();
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("path", f.getAbsolutePath());
            c.ok(o);
        });

        r.on("fs.rename", Router.IO, (Ctx c) -> {
            File from = new File(c.str("from"));
            File to = new File(c.str("to"));
            File parent = to.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            boolean ok = from.exists() && from.renameTo(to);
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("from", from.getAbsolutePath());
            o.put("to", to.getAbsolutePath());
            c.ok(o);
        });

        r.on("fs.archive", Router.IO, (Ctx c) -> {
            JSONArray paths = c.args.optJSONArray("paths");
            List<String> list = new ArrayList<>();
            if (paths != null) for (int i = 0; i < paths.length(); i++) list.add(paths.optString(i));
            if (list.isEmpty()) {
                c.fail("paths required");
                return;
            }
            String dest = c.str("dest", "");
            if (dest.isEmpty()) {
                File first = new File(list.get(0));
                dest = (first.isDirectory() ? first.getParent() : first.getParent())
                        + "/" + (first.isDirectory() ? first.getName() : "archive")
                        + "-" + System.currentTimeMillis() + ".7z";
            }
            c.ok(FileBrowser.archive(list, dest));
        });

        r.on("fs.search", Router.IO, (Ctx c) -> {
            String root = c.str("path", "/sdcard");
            String q = c.str("query", "").toLowerCase();
            int limit = U.clamp(c.i("limit", 300), 1, 2000);
            JSONArray hits = new JSONArray();
            search(new File(root), q, hits, limit, 0);
            JSONObject o = new JSONObject();
            o.put("root", root);
            o.put("query", q);
            o.put("hits", hits);
            c.ok(o);
        });
    }

    private static void search(File dir, String q, JSONArray hits, int limit, int depth) {
        if (hits.length() >= limit || depth > 12 || dir == null) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (hits.length() >= limit) return;
            try {
                if (f.getName().toLowerCase().contains(q)) {
                    JSONObject o = new JSONObject();
                    o.put("name", f.getName());
                    o.put("path", f.getAbsolutePath());
                    o.put("dir", f.isDirectory());
                    o.put("size", f.length());
                    hits.put(o);
                }
                if (f.isDirectory() && !f.getName().startsWith(".")) {
                    search(f, q, hits, limit, depth + 1);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** Binary chunk from the viewer. */
    public static void onBinary(Frame.Parsed p) {
        try {
            JSONObject h = new JSONObject(p.header);
            String xid = h.optString("xid", "");
            Upload up = UPLOADS.get(xid);
            if (up == null) return;
            long off = h.optLong("off", -1);
            if (off >= 0 && off != up.written) return; // out of order: drop
            up.raf.write(p.body, p.bodyOff, p.bodyLen);
            up.written += p.bodyLen;
        } catch (Throwable t) {
            U.w("fs", "chunk: " + t.getMessage());
        }
    }
}
