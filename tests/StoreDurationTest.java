import android.content.Context;
import android.util.Log;

import com.tvguo.castlist.Store;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * build 145（v31 复审 P4-1 / P4-2 / P4-3）：Store.fillDurationIfMissing 回归单测。
 *
 * 覆盖：
 *   1) 回填：空 / 00:00:00 / 0:00:00 / 00:00:00.000 都可被真实时长回填；
 *   2) 不覆盖：已有准确时长的记录绝不覆盖；已回填过的再次调用是幂等的（不写盘、rev 不变）；
 *   3) 不 touch：record_date 不变、记录顺序不变；
 *   4) P4-3：带小数秒的新值（00:09:31.500）回填后规范成 HH:MM:SS（00:09:31）；
 *   5) P4-1：1193047:00:00 / 596524:00:00 / 00:99:99 / -1:00:00 一律拒绝，不落盘；
 *   6) 落盘失败回滚（A04）：返回 false、内存旧值恢复、rev 不变；
 *   7) 未知 URL / null 入参安全返回 false。
 *
 * 运行（不依赖 Android SDK，只需 org.json 实现 jar）：
 *   javac -encoding UTF-8 -d .temp/tests_storedur -cp "%J%" ^
 *     tests/stubs/android/util/Log.java tests/stubs/android/content/Context.java ^
 *     tests/stubs/android/content/SharedPreferences.java ^
 *     apk_project/src/com/tvguo/castlist/Store.java tests/StoreDurationTest.java
 *   java -cp ".temp/tests_storedur;%J%" StoreDurationTest
 */
public class StoreDurationTest {

    static int pass = 0, fail = 0;
    static File dir;

    static void ok(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
            System.out.println("PASS " + name + (detail.isEmpty() ? "" : " (" + detail + ")"));
        } else {
            fail++;
            System.out.println("FAIL " + name + " " + detail);
        }
    }

    /** Windows 上 File.renameTo 不能覆盖已存在目标文件 —— 与 StoreSnapshotTest 同一适配。 */
    static void winRenameFix() {
        File f = new File(dir, "cast_playlist.json");
        if (f.exists()) f.delete();
        File t = new File(dir, "cast_playlist.json.tmp");
        if (t.exists()) t.delete();
    }

    static JSONObject rec(String url, String title, String dur) throws Exception {
        JSONObject o = new JSONObject();
        o.put("video_url", url);
        o.put("title", title);
        o.put("record_date", "2026-12-29 10:00:00");
        o.put("site_id", "xigua");
        o.put("duration", dur);
        return o;
    }

    static JSONObject byUrl(JSONArray arr, String url) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && url.equals(o.optString("video_url", ""))) return o;
        }
        return null;
    }

    static String durOf(Store store, String url) {
        JSONObject o = byUrl(store.all(), url);
        return o == null ? "<missing>" : o.optString("duration", "<none>");
    }

    static List<Integer> idOrder(Store store) {
        JSONArray arr = store.all();
        List<Integer> ids = new ArrayList<Integer>();
        for (int i = 0; i < arr.length(); i++) ids.add(arr.optJSONObject(i).optInt("id"));
        return ids;
    }

    public static void main(String[] args) throws Exception {
        dir = new File(System.getProperty("java.io.tmpdir"),
                "castlist_storedur_test_" + System.currentTimeMillis());
        dir.mkdirs();
        Store store = Store.getInstance(new Context(dir));

        String A = "http://cdn.example.com/vod/a.mp4";
        String B = "http://cdn.example.com/vod/b.mp4";
        String C = "http://cdn.example.com/vod/c.mp4";
        String D = "http://cdn.example.com/vod/d.mp4";
        String E = "http://cdn.example.com/vod/e.mp4";
        String F = "http://cdn.example.com/vod/f.mp4";
        String G = "http://cdn.example.com/vod/g.mp4";

        String[] urls = {A, B, C, D, E, F, G};
        String[] durs = {"00:00:00", "00:12:11", "", "00:00:00.000", "0:00:00", "00:00:00", "00:00:00"};
        for (int i = 0; i < urls.length; i++) {
            winRenameFix();
            store.add(rec(urls[i], "片 " + i, durs[i]));
        }
        ok("setup: 7 records", store.size() == 7, "size=" + store.size());

        List<Integer> orderBefore = idOrder(store);

        // ---------- 1) 回填 ----------
        winRenameFix();
        ok("fill 00:00:00 -> 00:09:31", store.fillDurationIfMissing(A, "00:09:31"), "");
        ok("A duration = 00:09:31", "00:09:31".equals(durOf(store, A)), durOf(store, A));

        winRenameFix();
        ok("fill empty -> 00:05:00", store.fillDurationIfMissing(C, "00:05:00"), "");
        ok("C duration = 00:05:00", "00:05:00".equals(durOf(store, C)), durOf(store, C));

        winRenameFix();
        ok("fill 00:00:00.000 (P4-3) -> 00:09:31", store.fillDurationIfMissing(D, "00:09:31"), "");
        ok("D duration = 00:09:31", "00:09:31".equals(durOf(store, D)), durOf(store, D));

        winRenameFix();
        ok("fill 0:00:00 -> 0:03:01", store.fillDurationIfMissing(E, "0:03:01"), "");
        ok("E normalized to 00:03:01", "00:03:01".equals(durOf(store, E)), durOf(store, E));

        // ---------- 2) P4-3：新值带小数秒 → 回填并规范成 HH:MM:SS ----------
        winRenameFix();
        ok("fill fractional new value 00:09:31.500", store.fillDurationIfMissing(G, "00:09:31.500"), "");
        ok("G normalized to 00:09:31", "00:09:31".equals(durOf(store, G)), durOf(store, G));

        // ---------- 3) 不覆盖 / 幂等 / 不写盘 ----------
        winRenameFix();
        ok("B (00:12:11) not overwritten", !store.fillDurationIfMissing(B, "00:01:00"), "");
        ok("B duration still 00:12:11", "00:12:11".equals(durOf(store, B)), durOf(store, B));

        int savesBefore = Log.saveCalls;
        long revBefore = store.revision();
        ok("A second fill rejected", !store.fillDurationIfMissing(A, "00:10:00"), "");
        ok("no save when nothing changed", Log.saveCalls == savesBefore,
                "saves=" + Log.saveCalls + " before=" + savesBefore);
        ok("rev unchanged", store.revision() == revBefore, revBefore + " -> " + store.revision());

        // ---------- 4) 不 touch：record_date 不变、顺序不变 ----------
        JSONObject aRec = byUrl(store.all(), A);
        ok("record_date untouched", aRec != null && "2026-12-29 10:00:00".equals(aRec.optString("record_date", "")),
                aRec == null ? "missing" : aRec.optString("record_date", ""));
        ok("record order unchanged", idOrder(store).equals(orderBefore), "");

        // ---------- 5) P4-1：溢出 / 越界一律拒绝 ----------
        int savesBeforeBad = Log.saveCalls;
        String[] bad = {"1193047:00:00", "596524:00:00", "00:99:99", "00:00:99", "-1:00:00", "abc", "00:12"};
        for (int i = 0; i < bad.length; i++) {
            ok("reject bad duration " + bad[i], !store.fillDurationIfMissing(F, bad[i]), "");
        }
        ok("F still 00:00:00 after bad inputs", "00:00:00".equals(durOf(store, F)), durOf(store, F));
        ok("no save for bad inputs", Log.saveCalls == savesBeforeBad,
                "saves=" + Log.saveCalls + " before=" + savesBeforeBad);

        // ---------- 6) 入参安全 ----------
        ok("unknown url -> false", !store.fillDurationIfMissing("http://cdn.example.com/nope.mp4", "00:01:00"), "");
        ok("null url -> false", !store.fillDurationIfMissing(null, "00:01:00"), "");
        ok("null duration -> false", !store.fillDurationIfMissing(F, null), "");

        // ---------- 7) 落盘失败回滚（A04） ----------
        long revBeforeFail = store.revision();
        int sizeBeforeFail = store.size();
        File idx = new File(dir, "cast_playlist.json");
        if (idx.exists()) idx.delete();
        idx.mkdirs(); // 同名目录占位 → save() 必然失败
        boolean filled = store.fillDurationIfMissing(F, "00:01:00");
        ok("save failure -> returns false", !filled, "");
        ok("save failure -> memory rolled back", "00:00:00".equals(durOf(store, F)), durOf(store, F));
        ok("save failure -> rev unchanged", store.revision() == revBeforeFail,
                revBeforeFail + " -> " + store.revision());
        ok("save failure -> size unchanged", store.size() == sizeBeforeFail,
                "size=" + store.size() + " before=" + sizeBeforeFail);
        if (idx.exists()) idx.delete(); // 收尾

        System.out.println("---");
        System.out.println("passed=" + pass + " failed=" + fail);
        if (fail > 0) System.exit(1);
    }
}
