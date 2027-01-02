import android.content.Context;
import android.util.Log;

import com.tvguo.castlist.Store;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;

/**
 * build 170 回归（v38 P2-05）：补全元数据不再 touch。
 *
 * 覆盖：
 *   1) add(info, false) 重复记录只补缺失字段（占位标题/duration/image/site_id），
 *      record_date 不变、顺序不变、rev 仅 +1、lastAddFailed=false；
 *   2) 无变化重复（touch=false）不写盘（saveCalls=0、rev 不变）；
 *   3) add(info, true) 与单参 add(info) 仍更新时间并置顶（旧语义）；
 *   4) 新记录即使 touch=false 也正常入库并保留传入 record_date；
 *   5) 补全落盘失败：字段回滚、rev 不变、lastAddFailed=true、顺序不变；恢复后重试成功；
 *      补全失败 + touchExisting=true 时 touch 也回滚且 lastAddFailed 仍为 true；
 *   6) 磁盘索引（重读 JSON）与内存顺序/字段/时间一致。
 *
 * 运行（在仓库根目录）：
 *   java -cp ".temp/verify170_tests;.temp/verify170_classes;<android-json.jar>;tests/stubs" StoreAddTouchTest
 */
public class StoreAddTouchTest {

    static int pass = 0, fail = 0;

    static void ok(String name, boolean cond, String detail) {
        if (cond) { pass++; System.out.println("PASS " + name + (detail.isEmpty() ? "" : " (" + detail + ")")); }
        else { fail++; System.out.println("FAIL " + name + " " + detail); }
    }

    static File newDir(String tag) {
        File d = new File(System.getProperty("java.io.tmpdir"),
                "castlist_addtouch_" + tag + "_" + System.nanoTime());
        d.mkdirs();
        return d;
    }

    static Store newStore(File dir) throws Exception {
        Field f = Store.class.getDeclaredField("instance");
        f.setAccessible(true);
        f.set(null, null);
        return Store.getInstance(new Context(dir));
    }

    static JSONObject rec(String url, String title, String duration, String image, String site, String date)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("video_url", url);
        o.put("title", title);
        o.put("duration", duration);
        o.put("image_url", image);
        o.put("site_id", site);
        o.put("record_date", date);
        return o;
    }

    static void winRenameFix(File dir) {
        File f = new File(dir, "cast_playlist.json");
        if (f.isFile()) f.delete();
        File t = new File(dir, "cast_playlist.json.tmp");
        if (t.exists()) t.delete();
    }

    static byte[] readBytes(File f) throws Exception {
        FileInputStream is = new FileInputStream(f);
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

    static JSONArray readIndex(File dir) throws Exception {
        File f = new File(dir, "cast_playlist.json");
        return new JSONArray(new String(readBytes(f), "UTF-8"));
    }

    static JSONObject byUrl(JSONArray arr, String url) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && url.equals(o.optString("video_url", ""))) return o;
        }
        return null;
    }

    static int idxOf(JSONArray arr, String url) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && url.equals(o.optString("video_url", ""))) return i;
        }
        return -1;
    }

    static String order(JSONArray arr) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(o.optString("title", ""));
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        final String UA = "http://x.example.com/a.mp4";
        final String UB = "http://x.example.com/b.mp4";
        final String UC = "http://x.example.com/c.mp4";
        final String D1 = "2027-01-01 10:00:00";
        final String D2 = "2027-01-01 10:01:00";
        final String D3 = "2027-01-01 10:02:00";
        final String D4 = "2027-01-02 09:00:00";
        final String D5 = "2027-01-02 09:05:00";
        final String D6 = "2027-01-02 09:06:00";
        final String D7 = "2027-01-02 09:07:00";

        // ================= 1) 补全不 touch / 真重复仍 touch =================
        File dir1 = newDir("order");
        Store s = newStore(dir1);
        winRenameFix(dir1);
        ok("new A (placeholder) returns true", s.add(rec(UA, "(无标题)", "", "", "other", D1)), "");
        winRenameFix(dir1);
        ok("new B returns true", s.add(rec(UB, "片B", "00:02:00", "http://i/b.jpg", "other", D2)), "");
        winRenameFix(dir1);
        ok("new C returns true", s.add(rec(UC, "片C", "00:03:00", "http://i/c.jpg", "other", D3)), "");
        JSONArray a0 = s.all();
        ok("initial order A,B,C", "(无标题),片B,片C".equals(order(a0)), order(a0));

        // 1a) 无变化重复（touch=false）→ 不写盘、不动时间/顺序
        long rev0 = s.revision();
        Log.saveCalls = 0;
        boolean r1 = s.add(rec(UB, "片B", "00:02:00", "http://i/b.jpg", "other", D4), false);
        JSONArray a1 = s.all();
        JSONObject b1 = byUrl(a1, UB);
        ok("no-change touch=false returns false", !r1, "");
        ok("no-change touch=false lastAddFailed=false", !s.lastAddFailed(), "");
        ok("no-change touch=false no save", Log.saveCalls == 0, "saveCalls=" + Log.saveCalls);
        ok("no-change touch=false rev unchanged", s.revision() == rev0, "rev=" + s.revision());
        ok("no-change touch=false B date unchanged", b1 != null && D2.equals(b1.optString("record_date", "")),
                b1 == null ? "null" : b1.optString("record_date", ""));
        ok("no-change touch=false order unchanged", "(无标题),片B,片C".equals(order(a1)), order(a1));

        // 1b) 补全（touch=false）：标题/duration/image 补上；时间/顺序不变；只写盘一次
        winRenameFix(dir1);
        rev0 = s.revision();
        Log.saveCalls = 0;
        boolean r2 = s.add(rec(UA, "真实标题A", "00:10:00", "http://i/a.jpg", "other", D4), false);
        JSONArray a2 = s.all();
        JSONObject a2a = byUrl(a2, UA);
        ok("fill touch=false returns false", !r2, "");
        ok("fill touch=false lastAddFailed=false", !s.lastAddFailed(), "");
        ok("fill touch=false saves once", Log.saveCalls == 1, "saveCalls=" + Log.saveCalls);
        ok("fill touch=false rev +1", s.revision() == rev0 + 1, rev0 + " -> " + s.revision());
        ok("fill touch=false title filled", a2a != null && "真实标题A".equals(a2a.optString("title", "")),
                a2a == null ? "null" : a2a.optString("title", ""));
        ok("fill touch=false duration filled", a2a != null && "00:10:00".equals(a2a.optString("duration", "")), "");
        ok("fill touch=false image filled", a2a != null && "http://i/a.jpg".equals(a2a.optString("image_url", "")), "");
        ok("fill touch=false record_date unchanged", a2a != null && D1.equals(a2a.optString("record_date", "")),
                a2a == null ? "null" : a2a.optString("record_date", ""));
        ok("fill touch=false order unchanged", "真实标题A,片B,片C".equals(order(a2)), order(a2));
        JSONArray disk2 = readIndex(dir1);
        JSONObject diskA = byUrl(disk2, UA);
        ok("fill touch=false disk order", "真实标题A,片B,片C".equals(order(disk2)), order(disk2));
        ok("fill touch=false disk A title/date consistent",
                diskA != null && "真实标题A".equals(diskA.optString("title", ""))
                        && D1.equals(diskA.optString("record_date", "")), "");

        // 1c) 真重复（touch=true）：更新时间并置顶（移到末尾）
        winRenameFix(dir1);
        rev0 = s.revision();
        Log.saveCalls = 0;
        boolean r3 = s.add(rec(UA, "真实标题A", "00:10:00", "http://i/a.jpg", "other", D5), true);
        JSONArray a3 = s.all();
        JSONObject a3a = byUrl(a3, UA);
        ok("touch=true duplicate returns false", !r3, "");
        ok("touch=true lastAddFailed=false", !s.lastAddFailed(), "");
        ok("touch=true saves once (no field change)", Log.saveCalls == 1, "saveCalls=" + Log.saveCalls);
        ok("touch=true date updated", a3a != null && D5.equals(a3a.optString("record_date", "")), "");
        ok("touch=true moved to end", "片B,片C,真实标题A".equals(order(a3)), order(a3));
        ok("touch=true disk order", "片B,片C,真实标题A".equals(order(readIndex(dir1))), order(readIndex(dir1)));

        // 1d) 单参 add(info) 仍 touch（旧语义不变）
        winRenameFix(dir1);
        boolean r4 = s.add(rec(UB, "片B", "00:02:00", "http://i/b.jpg", "other", D6));
        JSONArray a4 = s.all();
        JSONObject b4 = byUrl(a4, UB);
        ok("single-arg add duplicate returns false", !r4, "");
        ok("single-arg add still touches date", b4 != null && D6.equals(b4.optString("record_date", "")),
                b4 == null ? "null" : b4.optString("record_date", ""));
        ok("single-arg add still moves to end", "片C,真实标题A,片B".equals(order(a4)), order(a4));

        // 1e) 已齐全记录 touch=false：不动时间/顺序、不写盘
        rev0 = s.revision();
        Log.saveCalls = 0;
        boolean r5 = s.add(rec(UB, "片B", "00:02:00", "http://i/b.jpg", "other", D7), false);
        JSONArray a5 = s.all();
        JSONObject b5 = byUrl(a5, UB);
        ok("complete touch=false no save / rev unchanged",
                !r5 && Log.saveCalls == 0 && s.revision() == rev0,
                "saveCalls=" + Log.saveCalls + " rev=" + s.revision());
        ok("complete touch=false keeps date D6 and order",
                b5 != null && D6.equals(b5.optString("record_date", "")) && "片C,真实标题A,片B".equals(order(a5)),
                order(a5));

        // ================= 2) site_id 修正也走补全而不 touch =================
        File dir2 = newDir("site");
        Store s2 = newStore(dir2);
        final String US = "http://bilibili.com/video/BV1xx";
        final String UT = "http://x.example.com/t.mp4";
        winRenameFix(dir2);
        s2.add(rec(US, "完整标题S", "00:03:00", "http://i/s.jpg", "other", D1), false);
        winRenameFix(dir2);
        s2.add(rec(UT, "片T", "00:04:00", "http://i/t.jpg", "other", D2), false);
        winRenameFix(dir2);
        long revS = s2.revision();
        Log.saveCalls = 0;
        boolean rs = s2.add(rec(US, "完整标题S", "00:03:00", "http://i/s.jpg", "other", D5), false);
        JSONArray sa = s2.all();
        JSONObject sRec = byUrl(sa, US);
        ok("site fix touch=false returns false + saved once + rev +1",
                !rs && Log.saveCalls == 1 && s2.revision() == revS + 1,
                "saveCalls=" + Log.saveCalls + " rev=" + s2.revision());
        ok("site fix touch=false site_id=bilibili / date unchanged / order S,T",
                sRec != null && "bilibili".equals(sRec.optString("site_id", ""))
                        && D1.equals(sRec.optString("record_date", ""))
                        && "完整标题S,片T".equals(order(sa)),
                sRec == null ? "null" : sRec.optString("site_id", "") + " " + order(sa));

        // ================= 3) 新记录 touch=false 仍正常入库 =================
        File dir3 = newDir("newrec");
        Store s3 = newStore(dir3);
        winRenameFix(dir3);
        boolean rn = s3.add(rec(UA, "新片", "00:01:00", "http://i/n.jpg", "other", D3), false);
        JSONArray na = s3.all();
        JSONObject nr = byUrl(na, UA);
        ok("new record with touch=false still inserted",
                rn && s3.size() == 1 && !s3.lastAddFailed() && nr != null
                        && D3.equals(nr.optString("record_date", "")) && nr.optInt("id", 0) == 1,
                "size=" + s3.size());
        ok("new record disk has it", readIndex(dir3).length() == 1, "");

        // ================= 4) 补全落盘失败回滚 + 重试 =================
        File dir4 = newDir("rollback");
        Store s4 = newStore(dir4);
        final String UF = "http://x.example.com/f.mp4";
        final String UG = "http://x.example.com/g.mp4";
        final String DF = "2027-01-01 11:00:00";
        final String DG = "2027-01-01 11:01:00";
        final String DN = "2027-01-02 12:00:00";
        winRenameFix(dir4);
        s4.add(rec(UF, "(无标题)", "", "", "other", DF), false);
        winRenameFix(dir4);
        s4.add(rec(UG, "片G", "00:07:00", "http://i/g.jpg", "other", DG), false);
        JSONArray before = s4.all();
        long revF = s4.revision();

        // 4a) 破坏索引路径（目录占位）→ 补全 save 失败
        File idx4 = new File(dir4, "cast_playlist.json");
        idx4.delete();
        idx4.mkdirs();
        Log.saveCalls = 0;
        boolean rf = s4.add(rec(UF, "真标题F", "00:05:00", "http://i/f.jpg", "other", DN), false);
        JSONArray afterFail = s4.all();
        JSONObject fAfter = byUrl(afterFail, UF);
        ok("fill fail returns false", !rf, "");
        ok("fill fail lastAddFailed=true", s4.lastAddFailed(), "");
        ok("fill fail attempted save once", Log.saveCalls == 1, "saveCalls=" + Log.saveCalls);
        ok("fill fail rev unchanged", s4.revision() == revF, "rev=" + s4.revision());
        ok("fill fail title rolled back", fAfter != null && "(无标题)".equals(fAfter.optString("title", "")),
                fAfter == null ? "null" : fAfter.optString("title", ""));
        ok("fill fail duration/image rolled back",
                fAfter != null && fAfter.optString("duration", "").isEmpty()
                        && fAfter.optString("image_url", "").isEmpty(), "");
        ok("fill fail record_date untouched", fAfter != null && DF.equals(fAfter.optString("record_date", "")), "");
        ok("fill fail order untouched F,G", "(无标题),片G".equals(order(afterFail)), order(afterFail));
        ok("fill fail memory equals pre-call snapshot",
                before.toString().equals(afterFail.toString()), "");

        // 恢复索引路径后重试 → 成功补全且仍不 touch
        idx4.delete();
        winRenameFix(dir4);
        Log.saveCalls = 0;
        boolean rf2 = s4.add(rec(UF, "真标题F", "00:05:00", "http://i/f.jpg", "other", DN), false);
        JSONArray afterRetry = s4.all();
        JSONObject fRetry = byUrl(afterRetry, UF);
        ok("retry after restore: returns false / lastAddFailed=false / saved once / rev +1",
                !rf2 && !s4.lastAddFailed() && Log.saveCalls == 1 && s4.revision() == revF + 1,
                "saveCalls=" + Log.saveCalls + " rev=" + s4.revision());
        ok("retry after restore: fields filled, date unchanged, order F,G",
                fRetry != null && "真标题F".equals(fRetry.optString("title", ""))
                        && "00:05:00".equals(fRetry.optString("duration", ""))
                        && "http://i/f.jpg".equals(fRetry.optString("image_url", ""))
                        && DF.equals(fRetry.optString("record_date", ""))
                        && "真标题F,片G".equals(order(afterRetry)),
                order(afterRetry));
        JSONArray diskF = readIndex(dir4);
        JSONObject diskFR = byUrl(diskF, UF);
        ok("retry after restore: disk consistent",
                diskFR != null && "真标题F".equals(diskFR.optString("title", ""))
                        && DF.equals(diskFR.optString("record_date", ""))
                        && "真标题F,片G".equals(order(diskF)), "");

        // 4b) 字段无变化 + touchExisting=true：仅 touch 落盘失败 → 时间/顺序回滚；
        //     fill 无失败，lastAddFailed 仍为 false（旧重复语义）
        long revG = s4.revision();
        idx4.delete();
        idx4.mkdirs();
        Log.saveCalls = 0;
        boolean rft = s4.add(rec(UF, "真标题F", "00:06:00", "http://i/f.jpg", "other", DN), true);
        JSONArray afterFail2 = s4.all();
        JSONObject f2 = byUrl(afterFail2, UF);
        ok("touch-only fail returns false / lastAddFailed=false / rev unchanged",
                !rft && !s4.lastAddFailed() && s4.revision() == revG,
                "rev=" + s4.revision());
        ok("touch-only fail keeps duration 00:05:00",
                f2 != null && "00:05:00".equals(f2.optString("duration", "")),
                f2 == null ? "null" : f2.optString("duration", ""));
        ok("touch-only fail date rolled back / order still F,G",
                f2 != null && DF.equals(f2.optString("record_date", ""))
                        && "真标题F,片G".equals(order(afterFail2)),
                order(afterFail2));
        ok("touch-only fail attempted 1 save (touch)",
                Log.saveCalls == 1, "saveCalls=" + Log.saveCalls);
        idx4.delete();

        // 4c) 补全失败 + touchExisting=true：fill 与 touch 都回滚，lastAddFailed=true
        File dir5 = newDir("filltouchfail");
        Store s5 = newStore(dir5);
        final String UH = "http://x.example.com/h.mp4";
        final String DH = "2027-01-01 12:00:00";
        winRenameFix(dir5);
        s5.add(rec(UH, "(无标题)", "", "", "other", DH), false);
        winRenameFix(dir5);
        boolean r5n = s5.add(rec(UG, "片G", "00:07:00", "http://i/g.jpg", "other", DG), false);
        ok("4c seed second record", r5n, "");
        File idx5 = new File(dir5, "cast_playlist.json");
        idx5.delete();
        idx5.mkdirs();
        long revH = s5.revision();
        Log.saveCalls = 0;
        boolean rf3 = s5.add(rec(UH, "真标题H", "00:09:00", "http://i/h.jpg", "other", DN), true);
        JSONArray afterFail3 = s5.all();
        JSONObject h2 = byUrl(afterFail3, UH);
        ok("fill+touch fail returns false / lastAddFailed=true / rev unchanged",
                !rf3 && s5.lastAddFailed() && s5.revision() == revH,
                "rev=" + s5.revision());
        ok("fill+touch fail title/duration rolled back",
                h2 != null && "(无标题)".equals(h2.optString("title", ""))
                        && h2.optString("duration", "").isEmpty(),
                h2 == null ? "null" : h2.optString("title", ""));
        ok("fill+touch fail date rolled back / order still H,G",
                h2 != null && DH.equals(h2.optString("record_date", ""))
                        && "(无标题),片G".equals(order(afterFail3)),
                order(afterFail3));
        ok("fill+touch fail attempted 2 saves (fill + touch)",
                Log.saveCalls == 2, "saveCalls=" + Log.saveCalls);
        idx5.delete();

        // ================= 5) 重读磁盘（模拟重启）顺序/时间一致 =================
        // 4b 后磁盘无索引（被临时目录替换又删掉）；用一次成功 touch=true 写回当前内存
        boolean repersist = s4.add(rec(UF, "真标题F", "00:05:00", "http://i/f.jpg", "other", DN), true);
        ok("re-persist via touch returns false", !repersist, "");
        File dir1idx = new File(dir1, "cast_playlist.json");
        ok("dir1 index file exists for reload", dir1idx.isFile(), "");
        Store sReload = newStore(dir1);
        JSONArray reloaded = sReload.all();
        ok("reload dir1: size 3 + order",
                reloaded.length() == 3 && "片C,真实标题A,片B".equals(order(reloaded)),
                "size=" + reloaded.length() + " order=" + order(reloaded));
        JSONObject rb = byUrl(reloaded, UB);
        ok("reload dir1: B date D6 persisted", rb != null && D6.equals(rb.optString("record_date", "")), "");
        JSONObject ra = byUrl(reloaded, UA);
        ok("reload dir1: A title + date D5 persisted",
                ra != null && "真实标题A".equals(ra.optString("title", ""))
                        && D5.equals(ra.optString("record_date", "")), "");

        System.out.println("---- " + (fail == 0 ? "ALL PASS" : "FAILED") + " pass=" + pass + " fail=" + fail + " ----");
        if (fail > 0) System.exit(1);
    }
}
