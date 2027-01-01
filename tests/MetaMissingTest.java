import android.content.Context;

import com.tvguo.castlist.Store;

import org.json.JSONObject;

import java.io.File;

/**
 * build 160（v37 评审 P2-05）回归：Store.metaMissingFor —— 以「已保存记录缺什么、
 * 本轮能补什么」判断是否值得再走一次 add→fillMissing。
 *
 * 核心场景（旧口径的 bug）：标题与时长在同一轮 SOAP 到达，时长先被
 * fillDurationIfMissing 回填后，旧 metaMissing（看本次 SOAP 值）判 false 提前
 * return，标题永远进不了记录。新口径下此时仍应返回 true（记录标题还缺）。
 *
 * 运行（同 StoreSnapshotTest，需 org.json 实现 jar + 已编译的 build 160 类）：
 *   javac -encoding UTF-8 -d .temp/verify160_tests -cp ".temp/v160_classes;<android-json.jar>" tests/MetaMissingTest.java tests/stubs/**
 *   java -cp ".temp/verify160_tests;.temp/v160_classes;<android-json.jar>" MetaMissingTest
 */
public class MetaMissingTest {

    static int pass = 0, fail = 0;
    static File dir;

    static void ok(String name, boolean cond, String detail) {
        if (cond) { pass++; System.out.println("PASS " + name + (detail.isEmpty() ? "" : " (" + detail + ")")); }
        else { fail++; System.out.println("FAIL " + name + " " + detail); }
    }

    static JSONObject rec(String url, String title, String duration, String image) throws Exception {
        JSONObject o = new JSONObject();
        o.put("video_url", url);
        o.put("title", title);
        o.put("record_date", "2027-01-01 06:00:00");
        o.put("site_id", "other");
        o.put("duration", duration);
        o.put("image_url", image);
        return o;
    }

    /** Windows 上 rename 不能覆盖已有文件——每次写盘前清掉索引与 tmp（同 StoreSnapshotTest）。 */
    static void winRenameFix() {
        File f = new File(dir, "cast_playlist.json");
        if (f.exists()) f.delete();
        File t = new File(dir, "cast_playlist.json.tmp");
        if (t.exists()) t.delete();
    }

    public static void main(String[] args) throws Exception {
        dir = new File(System.getProperty("java.io.tmpdir"),
                "castlist_metamissing_test_" + System.currentTimeMillis());
        dir.mkdirs();
        Context ctx = new Context(dir);
        Store store = Store.getInstance(ctx);

        // ---------- 1) 无记录 → 不触发补全 ----------
        ok("无记录返回 false",
                !store.metaMissingFor("http://x.example.com/none.mp4", "标题", "00:10:00", "http://i/x.jpg"),
                "url 不存在");

        // ---------- 2) P2-05 核心场景：时长先回填，标题同轮到达 ----------
        winRenameFix();
        store.add(rec("http://x.example.com/a.mp4", "(无标题)", "", ""));
        // Poller 顺序：先 fillDurationIfMissing 回填时长……
        winRenameFix(); // Windows rename 语义：写盘前清旧索引（同 StoreSnapshotTest）
        boolean filled = store.fillDurationIfMissing("http://x.example.com/a.mp4", "00:12:34");
        ok("时长先被 fillDurationIfMissing 回填", filled, "filled=" + filled);
        // ……旧口径（title/duration 本次都非空 → metaMissing=false）会在这里提前 return；
        // 新口径：记录标题仍是占位「(无标题)」，本轮拿到真实标题 → 仍应补全。
        ok("P2-05：时长已回填、标题同轮到达，仍判定需要补全",
                store.metaMissingFor("http://x.example.com/a.mp4", "兵变疑云", "00:12:34", ""),
                "已存记录标题仍缺，本轮可补");

        // ---------- 3) 全部字段已齐 → 不再补全 ----------
        winRenameFix();
        store.add(rec("http://x.example.com/b.mp4", "完整片名", "00:20:00", "http://i/b.jpg"));
        ok("字段齐全返回 false",
                !store.metaMissingFor("http://x.example.com/b.mp4", "完整片名", "00:20:00", "http://i/b.jpg"),
                "标题/时长/封面都齐");

        // ---------- 4) 已存标题齐全 + 本轮标题为空 → 不触发 ----------
        ok("已存齐全、本轮标题为空 → false",
                !store.metaMissingFor("http://x.example.com/b.mp4", "", "00:20:00", "http://i/b.jpg"),
                "本轮拿不到可补的标题");

        // ---------- 5) 已存时长缺失、本轮拿到 >0 → 触发（时长分支兜底） ----------
        winRenameFix();
        store.add(rec("http://x.example.com/c.mp4", "有时长缺失片", "", "http://i/c.jpg"));
        ok("已存时长缺失、本轮可补 → true",
                store.metaMissingFor("http://x.example.com/c.mp4", "有时长缺失片", "01:02:03", "http://i/c.jpg"),
                "duration 分支");

        // ---------- 6) 本轮时长 00:00:00（电视没解析）→ 不触发 ----------
        winRenameFix();
        store.add(rec("http://x.example.com/d.mp4", "零时长片", "", ""));
        ok("本轮时长为 0 → 不触发",
                !store.metaMissingFor("http://x.example.com/d.mp4", "零时长片", "00:00:00", ""),
                "0 秒不算可补");

        // ---------- 7) 封面缺失、本轮拿到 → 触发 ----------
        winRenameFix();
        store.add(rec("http://x.example.com/e.mp4", "无封面片", "00:05:00", ""));
        ok("已存封面缺失、本轮可补 → true",
                store.metaMissingFor("http://x.example.com/e.mp4", "无封面片", "00:05:00", "http://i/e.jpg"),
                "image 分支");

        // ---------- 8) 已存占位标题、本轮也是占位 → 不触发 ----------
        winRenameFix();
        store.add(rec("http://x.example.com/f.mp4", "(无标题)", "00:08:00", "http://i/f.jpg"));
        ok("本轮标题也是占位 → false",
                !store.metaMissingFor("http://x.example.com/f.mp4", "(无标题)", "00:08:00", "http://i/f.jpg"),
                "占位换占位无意义");

        // ---------- 9) 另一条 URL 的记录不干扰 ----------
        ok("其它 URL 记录不干扰（b 已齐 → false）",
                !store.metaMissingFor("http://x.example.com/b.mp4", "完整片名", "00:20:00", "http://i/b.jpg"),
                "按 URL 精确匹配");

        // ---------- 10) url 空 → false ----------
        ok("url 为空返回 false", !store.metaMissingFor("", "t", "00:01:00", "i"), "防御");

        System.out.println("---- " + (fail == 0 ? "ALL PASS" : "FAILED") + " pass=" + pass + " fail=" + fail + " ----");
        if (fail > 0) System.exit(1);
    }
}
