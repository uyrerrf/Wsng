package com.zaka.nexus.fs;

import android.os.Environment;
import android.webkit.MimeTypeMap;

import com.zaka.nexus.util.U;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Filesystem browsing, sizing and archiving. */
public final class FileBrowser {

    private FileBrowser() {
    }

    public static JSONArray roots() {
        JSONArray arr = new JSONArray();
        List<File> candidates = new ArrayList<>();
        candidates.add(Environment.getExternalStorageDirectory());       // /storage/emulated/0
        candidates.add(Environment.getDataDirectory());                 // /data
        candidates.add(new File("/storage"));
        candidates.add(new File("/sdcard"));
        candidates.add(new File("/"));

        for (File f : candidates) {
            try {
                if (f == null || !f.exists()) continue;
                JSONObject o = new JSONObject();
                o.put("path", f.getAbsolutePath());
                o.put("name", f.getAbsolutePath().equals("/") ? "/ (root)" : f.getName());
                o.put("readable", f.canRead());
                o.put("writable", f.canWrite());
                o.put("free", f.getUsableSpace());
                o.put("total", f.getTotalSpace());
                arr.put(o);
            } catch (Throwable ignored) {
            }
        }
        return arr;
    }

    public static JSONObject list(String path, boolean showHidden) {
        JSONObject o = new JSONObject();
        File dir = new File(path);
        try {
            if (!dir.exists()) {
                o.put("error", "not found");
                return o;
            }
            if (!dir.isDirectory()) {
                o.put("error", "not a directory");
                return o;
            }
            File[] raw = dir.listFiles();
            if (raw == null) {
                o.put("error", "permission denied");
                return o;
            }
            Arrays.sort(raw, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });

            JSONArray items = new JSONArray();
            for (File f : raw) {
                if (!showHidden && f.getName().startsWith(".")) continue;
                JSONObject it = new JSONObject();
                it.put("name", f.getName());
                it.put("path", f.getAbsolutePath());
                it.put("dir", f.isDirectory());
                it.put("size", f.isDirectory() ? 0 : f.length());
                it.put("mtime", f.lastModified());
                it.put("readable", f.canRead());
                it.put("writable", f.canWrite());
                if (!f.isDirectory()) it.put("mime", mimeOf(f.getName()));
                items.put(it);
                if (items.length() >= 5000) break;
            }
            o.put("path", dir.getAbsolutePath());
            o.put("parent", dir.getParent());
            o.put("items", items);
            o.put("free", dir.getUsableSpace());
            o.put("total", dir.getTotalSpace());
            o.put("count", items.length());
        } catch (Throwable t) {
            try {
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    public static JSONObject stat(String path) {
        JSONObject o = new JSONObject();
        try {
            File f = new File(path);
            o.put("exists", f.exists());
            if (!f.exists()) return o;
            o.put("path", f.getAbsolutePath());
            o.put("dir", f.isDirectory());
            o.put("size", f.isDirectory() ? 0 : f.length());
            o.put("mtime", f.lastModified());
            o.put("readable", f.canRead());
            o.put("writable", f.canWrite());
            o.put("executable", f.canExecute());
            if (!f.isDirectory()) o.put("mime", mimeOf(f.getName()));
        } catch (Throwable ignored) {
        }
        return o;
    }

    public static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        return f.delete();
    }

    public static String mimeOf(String name) {
        try {
            String ext = MimeTypeMap.getFileExtensionFromUrl(name.replace(" ", "%20"));
            if (ext != null && !ext.isEmpty()) {
                String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase());
                if (m != null) return m;
            }
            String lower = name.toLowerCase();
            if (lower.endsWith(".apk")) return "application/vnd.android.package-archive";
            if (lower.endsWith(".mp4") || lower.endsWith(".mkv")) return "video/*";
            if (lower.endsWith(".mp3") || lower.endsWith(".m4a")) return "audio/*";
            if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
            if (lower.endsWith(".png")) return "image/png";
            if (lower.endsWith(".7z")) return "application/x-7z-compressed";
        } catch (Throwable ignored) {
        }
        return "application/octet-stream";
    }

    /** Compress a set of paths (files or whole folders) into one .7z. */
    public static JSONObject archive(List<String> paths, String dest) throws Exception {
        List<SevenZ.Entry> entries = new ArrayList<>();
        String baseName = null;

        for (String p : paths) {
            File f = new File(p);
            if (!f.exists()) continue;
            String base = f.isDirectory() ? f.getName() : "";
            if (baseName == null) baseName = base.isEmpty() ? "archive" : base;
            collect(f, f.isDirectory() ? base + "/" : f.getName(), entries);
        }
        if (entries.isEmpty()) throw new Exception("nothing to archive");

        File out = new File(dest);
        SevenZ.Stats st = SevenZ.write(out, entries);

        JSONObject o = new JSONObject();
        o.put("path", out.getAbsolutePath());
        o.put("size", out.length());
        o.put("files", st.files);
        o.put("dirs", st.dirs);
        o.put("bytesIn", st.bytesIn);
        o.put("ratio", st.bytesIn == 0 ? 0 : (double) out.length() / st.bytesIn);
        return o;
    }

    private static void collect(File f, String rel, List<SevenZ.Entry> out) {
        if (out.size() > 20000) return;
        if (f.isDirectory()) {
            out.add(new SevenZ.Entry(rel, f, true, f.lastModified()));
            File[] kids = f.listFiles();
            if (kids == null) return;
            Arrays.sort(kids, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File k : kids) collect(k, rel.endsWith("/") ? rel + k.getName() : rel + "/" + k.getName(), out);
        } else {
            out.add(new SevenZ.Entry(rel, f, false, f.lastModified()));
        }
    }
}
