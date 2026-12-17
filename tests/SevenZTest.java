import com.zaka.nexus.fs.SevenZ;
import java.io.*;
import java.nio.file.*;
import java.util.*;

public class SevenZTest {
    public static void main(String[] a) throws Exception {
        File root = new File("/tmp/7ztest/tree");
        deleteRec(root);
        root.mkdirs();
        write(new File(root, "hello.txt"), "hello world\n".repeat(500));
        write(new File(root, "data.bin"), randomBytes(200_000));
        File sub = new File(root, "nested/deep");
        sub.mkdirs();
        write(new File(root, "nested/deep/inside.txt"), "nested content here\n".repeat(1000));
        new File(root, "empty.txt").createNewFile();
        new File(root, "emptyDir").mkdirs();
        write(new File(root, "unicode 文件名.txt"), "中文测试内容\n".repeat(50));

        List<File> all = new ArrayList<>();
        for (File c : root.listFiles()) collect(c, all);
        Collections.sort(all);
        List<SevenZ.Entry> entries = new ArrayList<>();
        String base = root.getAbsolutePath() + "/";
        for (File f : all) {
            String rel = f.getAbsolutePath().substring(base.length());
            entries.add(new SevenZ.Entry(rel, f, f.isDirectory(), f.lastModified()));
        }
        File out = new File("/tmp/7ztest/out.7z");
        out.delete();
        long t0 = System.currentTimeMillis();
        SevenZ.Stats st = SevenZ.write(out, entries);
        System.out.println("entries=" + entries.size() + " files=" + st.files + " dirs=" + st.dirs
            + " in=" + st.bytesIn + " out=" + st.bytesOut + " ms=" + (System.currentTimeMillis()-t0));
        System.out.println("archive=" + out.length());
    }
    static void write(File f, String s) throws IOException { f.getParentFile().mkdirs(); Files.write(f.toPath(), s.getBytes("UTF-8")); }
    static void write(File f, byte[] b) throws IOException { f.getParentFile().mkdirs(); Files.write(f.toPath(), b); }
    static byte[] randomBytes(int n){ byte[] b=new byte[n]; new Random(42).nextBytes(b); return b; }
    static void collect(File f, List<File> out){ out.add(f); File[] k=f.listFiles(); if(k!=null) for(File c:k) collect(c,out); }
    static void deleteRec(File f){ if(f==null||!f.exists())return; File[] k=f.listFiles(); if(k!=null) for(File c:k) deleteRec(c); f.delete(); }
}
