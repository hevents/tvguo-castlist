import android.content.Context;

import com.tvguo.castlist.Store;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.Arrays;

/**
 * build 169 回归（v38 P2-03）：索引加载失败 / 保存拒绝 / 正常空库三态区分。
 *
 * 覆盖：
 *   1) 正常空库（无文件 / []）→ loadFailed=false、writable=true、saveRejected=false；
 *   2) 损坏索引（小文件解析失败）→ loadFailed=true、failKind=corrupt、只读保护、原件不变；
 *   3) 超过 16MB（合法 JSON 带尾部空白 / 非法内容）→ loadFailed=true、failKind=too_large、records 为空；
 *   4) save() 超限拒绝（load 成功 ~8.5MB，再 add ~8.5MB）→ loadFailed=false、writable=false、
 *      saveRejected=true、failKind=save_rejected、loadError 带原件路径、all() 仍有数据、
 *      原件字节不变、重启后仍能正常载入（D13）。
 *
 * 运行（同 StoreSnapshotTest，需 org.json 实现 jar + 已编译的 build 169 类）：
 *   java -cp ".temp/verify169_tests;.temp/verify169_classes;<android-json.jar>" StoreIndexStateTest
 */
public class StoreIndexStateTest {

    static int pass = 0, fail = 0;

    static void ok(String name, boolean cond, String detail) {
        if (cond) { pass++; System.out.println("PASS " + name + (detail.isEmpty() ? "" : " (" + detail + ")")); }
        else { fail++; System.out.println("FAIL " + name + " " + detail); }
    }

    static File newDir(String tag) {
        File d = new File(System.getProperty("java.io.tmpdir"),
                "castlist_index_state_" + tag + "_" + System.nanoTime());
        d.mkdirs();
        return d;
    }

    /** Store 是单例；每个场景重置 instance 才能用新目录重新 load()。 */
    static Store newStore(File dir) throws Exception {
        Field f = Store.class.getDeclaredField("instance");
        f.setAccessible(true);
        f.set(null, null);
        return Store.getInstance(new Context(dir));
    }

    static byte[] readBytes(File f) throws Exception {
        InputStream is = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            is.close();
        }
    }

    static void writeGarbage(File f, int total) throws Exception {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            byte[] head = "not a json array ".getBytes("UTF-8");
            fos.write(head);
            byte[] buf = new byte[65536];
            Arrays.fill(buf, (byte) 'x');
            int remain = total - head.length;
            while (remain > 0) {
                int n = Math.min(buf.length, remain);
                fos.write(buf, 0, n);
                remain -= n;
            }
        } finally {
            fos.close();
        }
    }

    static void writeOversizeWhitespace(File f, int total) throws Exception {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write("[]".getBytes("UTF-8"));
            byte[] buf = new byte[65536];
            Arrays.fill(buf, (byte) ' ');
            int remain = total - 2;
            while (remain > 0) {
                int n = Math.min(buf.length, remain);
                fos.write(buf, 0, n);
                remain -= n;
            }
        } finally {
            fos.close();
        }
    }

    static String bigString(int len) {
        char[] c = new char[len];
        Arrays.fill(c, 'a');
        return new String(c);
    }

    public static void main(String[] args) throws Exception {
        final long MAX = 16L * 1024 * 1024;

        // ---------- 1) 正常空库：文件不存在 ----------
        File d1 = newDir("empty_missing");
        Store s1 = newStore(d1);
        ok("empty_missing: loadFailed=false", !s1.isLoadFailed(), "failKind=" + s1.getFailKind());
        ok("empty_missing: writable=true", s1.isWritable(), "");
        ok("empty_missing: saveRejected=false", !s1.isSaveRejected(), "");
        ok("empty_missing: failKind empty", "".equals(s1.getFailKind()), s1.getFailKind());
        ok("empty_missing: size=0", s1.size() == 0, "size=" + s1.size());
        ok("empty_missing: loadError empty", s1.getLoadError().isEmpty(), s1.getLoadError());
        ok("empty_missing: indexFilePath absolute",
                s1.indexFilePath() != null && s1.indexFilePath().getAbsolutePath().endsWith("cast_playlist.json"),
                String.valueOf(s1.indexFilePath()));

        // ---------- 1b) 正常空库：[] 文件 ----------
        File d1b = newDir("empty_array");
        File idx1b = new File(d1b, "cast_playlist.json");
        FileOutputStream fos1b = new FileOutputStream(idx1b);
        fos1b.write("[]".getBytes("UTF-8"));
        fos1b.close();
        Store s1b = newStore(d1b);
        ok("empty_array: loadFailed=false", !s1b.isLoadFailed(), "failKind=" + s1b.getFailKind());
        ok("empty_array: writable=true", s1b.isWritable(), "");
        ok("empty_array: saveRejected=false", !s1b.isSaveRejected(), "");
        ok("empty_array: size=0", s1b.size() == 0, "size=" + s1b.size());

        // ---------- 2) 损坏小文件 ----------
        File d2 = newDir("corrupt");
        File idx2 = new File(d2, "cast_playlist.json");
        byte[] badBytes = "[{\"id\":1".getBytes("UTF-8");
        FileOutputStream fos2 = new FileOutputStream(idx2);
        fos2.write(badBytes);
        fos2.close();
        Store s2 = newStore(d2);
        ok("corrupt: loadFailed=true", s2.isLoadFailed(), "");
        ok("corrupt: failKind=corrupt", "corrupt".equals(s2.getFailKind()), s2.getFailKind());
        ok("corrupt: writable=false", !s2.isWritable(), "");
        ok("corrupt: saveRejected=false", !s2.isSaveRejected(), "");
        ok("corrupt: size=0", s2.size() == 0, "size=" + s2.size());
        ok("corrupt: loadError contains abs path",
                s2.getLoadError().contains(idx2.getAbsolutePath()), s2.getLoadError());
        JSONObject addOnCorrupt = new JSONObject();
        addOnCorrupt.put("video_url", "http://x.example.com/c.mp4");
        addOnCorrupt.put("title", "x");
        ok("corrupt: add refused", !s2.add(addOnCorrupt), "");
        ok("corrupt: original bytes unchanged",
                Arrays.equals(badBytes, readBytes(idx2)), "len=" + idx2.length());

        // ---------- 3a) 超过 16MB（合法 JSON + 尾部空白，Y04 同尺寸） ----------
        File d3 = newDir("too_large_valid");
        File idx3 = new File(d3, "cast_playlist.json");
        int bigLen = (int) (MAX + 16); // 16,777,232 B
        writeOversizeWhitespace(idx3, bigLen);
        ok("setup too_large_valid size", idx3.length() == bigLen, "len=" + idx3.length());
        Store s3 = newStore(d3);
        ok("too_large_valid: loadFailed=true", s3.isLoadFailed(), "");
        ok("too_large_valid: failKind=too_large", "too_large".equals(s3.getFailKind()), s3.getFailKind());
        ok("too_large_valid: writable=false", !s3.isWritable(), "");
        ok("too_large_valid: saveRejected=false", !s3.isSaveRejected(), "");
        ok("too_large_valid: size=0 (not loaded, not because empty)",
                s3.size() == 0, "size=" + s3.size());
        ok("too_large_valid: loadError contains abs path",
                s3.getLoadError().contains(idx3.getAbsolutePath()), s3.getLoadError());
        idx3.delete();

        // ---------- 3b) 超过 16MB（非法内容同样先按超限归类） ----------
        File d3b = newDir("too_large_invalid");
        File idx3b = new File(d3b, "cast_playlist.json");
        writeGarbage(idx3b, bigLen);
        Store s3b = newStore(d3b);
        ok("too_large_invalid: loadFailed=true", s3b.isLoadFailed(), "");
        ok("too_large_invalid: failKind=too_large", "too_large".equals(s3b.getFailKind()), s3b.getFailKind());
        ok("too_large_invalid: writable=false", !s3b.isWritable(), "");
        ok("too_large_invalid: saveRejected=false", !s3b.isSaveRejected(), "");
        idx3b.delete();

        // ---------- 4) save() 超限拒绝（D13）：load 成功（~8.5MB），add 后序列化 >16MB ----------
        File d4 = newDir("save_rejected");
        File idx4 = new File(d4, "cast_playlist.json");
        String pad = bigString(8_450_000);
        JSONObject seed = new JSONObject();
        seed.put("id", 1);
        seed.put("uuid", "uuid-seed-1");
        seed.put("video_url", "http://cdn.example.com/seed.mp4");
        seed.put("title", pad);
        seed.put("record_date", "2027-01-02 10:00:00");
        seed.put("site_id", "other");
        seed.put("duration", "00:01:00");
        FileOutputStream fos4 = new FileOutputStream(idx4);
        fos4.write(("[" + seed.toString() + "]").getBytes("UTF-8"));
        fos4.close();
        byte[] originalBytes = readBytes(idx4);
        ok("setup save_rejected: file < 16MB", idx4.length() < MAX && idx4.length() > 8_000_000L,
                "len=" + idx4.length());

        Store s4 = newStore(d4);
        ok("save_rejected: load succeeded", !s4.isLoadFailed() && s4.isWritable()
                && s4.size() == 1, "size=" + s4.size() + " fail=" + s4.getFailKind());
        long revBefore = s4.revision();
        JSONObject more = new JSONObject();
        more.put("video_url", "http://cdn.example.com/more.mp4");
        more.put("title", pad);
        more.put("record_date", "2027-01-02 11:00:00");
        more.put("site_id", "other");
        more.put("duration", "00:01:00");
        boolean added = s4.add(more);
        ok("save_rejected: add returns false (rolled back)", !added, "");
        ok("save_rejected: loadFailed stays false", !s4.isLoadFailed(), "");
        ok("save_rejected: writable=false", !s4.isWritable(), "");
        ok("save_rejected: saveRejected=true", s4.isSaveRejected(), "");
        ok("save_rejected: failKind=save_rejected", "save_rejected".equals(s4.getFailKind()), s4.getFailKind());
        ok("save_rejected: lastAddFailed=true", s4.lastAddFailed(), "");
        ok("save_rejected: rev unchanged", s4.revision() == revBefore,
                revBefore + " -> " + s4.revision());
        ok("save_rejected: all() still has 1 record", s4.size() == 1 && s4.all().length() == 1,
                "size=" + s4.size() + " all=" + s4.all().length());
        JSONArray snap4 = s4.all();
        ok("save_rejected: loaded data intact",
                snap4.optJSONObject(0) != null
                        && "http://cdn.example.com/seed.mp4".equals(snap4.optJSONObject(0).optString("video_url", "")),
                "");
        ok("save_rejected: loadError contains abs path",
                s4.getLoadError().contains(idx4.getAbsolutePath()), s4.getLoadError());
        ok("save_rejected: original file bytes unchanged",
                Arrays.equals(originalBytes, readBytes(idx4)), "len=" + idx4.length());
        ok("save_rejected: lastSaveOk=false", !s4.lastSaveOk(), "");

        // 重启（重新 load 同一目录）：原件仍是可读旧索引，不是损坏文件
        Store s4b = newStore(d4);
        ok("D13: restart loads original index normally",
                !s4b.isLoadFailed() && s4b.isWritable() && s4b.size() == 1,
                "size=" + s4b.size() + " fail=" + s4b.getFailKind());
        byte[] originalBytesAfter = readBytes(idx4);
        ok("save_rejected: original bytes still identical after restart",
                Arrays.equals(originalBytes, originalBytesAfter), "len=" + idx4.length());
        idx4.delete();

        System.out.println("---- " + (fail == 0 ? "ALL PASS" : "FAILED") + " pass=" + pass + " fail=" + fail + " ----");
        if (fail > 0) System.exit(1);
    }
}
