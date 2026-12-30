import android.content.Context;
import android.util.Log;

import com.tvguo.castlist.Store;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * v26-P4-4 回归基线：Store.all() 快照复用 + 批量删除只落盘一次。
 *
 * 覆盖：
 *   1) 同一 rev 下 all() 返回**同一份**快照（改前每次都「全量序列化 + 全量重新解析」）；
 *   2) 写入成功后 rev 递增、快照换新 —— 缓存不会读到陈旧数据；
 *   3) deleteIds(20 条) 只触发 **1 次** save() 落盘（清理路径批量化后 = 1 次落盘）；
 *   4) 单次落盘后磁盘文件内容完整（[]），不是半截 JSON；
 *   5) 对照组：逐条 delete() 20 次 = 20 次落盘（证明批量化确实省掉 19 次写盘）。
 *
 * 运行（不依赖 Android SDK，只需 org.json 实现 jar）：
 *   set J=<android-json.jar>
 *   javac -encoding UTF-8 -d .temp/tests_store -cp "%J%" ^
 *     tests/stubs/android/util/Log.java tests/stubs/android/content/Context.java ^
 *     tests/stubs/android/content/SharedPreferences.java ^
 *     apk_project/src/com/tvguo/castlist/Store.java tests/StoreSnapshotTest.java
 *   java -cp ".temp/tests_store;%J%" StoreSnapshotTest
 */
public class StoreSnapshotTest {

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

    /**
     * Windows 专用适配：java.io.File.renameTo 在 Windows 上**不能覆盖已存在的目标文件**
     * （Android / Linux 可以）。真机上的 save() 永远是「写 .tmp → rename 覆盖原文件」，
     * 单测在 Windows 上必须先删掉索引文件，rename 才能成功 —— 否则第 2 次写起 save() 全失败、
     * 记录被回滚，测的就不是被测逻辑了。
     * 差异仅此一处（文件系统语义），与被测行为（快照复用 / 落盘次数）无关。
     */
    static void winRenameFix() {
        File f = new File(dir, "cast_playlist.json");
        if (f.exists()) f.delete();
        File t = new File(dir, "cast_playlist.json.tmp");
        if (t.exists()) t.delete();
    }

    /** 造一条投屏记录（字段与 Poller 入库的一致） */
    static JSONObject rec(String url, String title) throws Exception {
        JSONObject o = new JSONObject();
        o.put("video_url", url);
        o.put("title", title);
        o.put("record_date", "2026-12-27 10:00:00");
        o.put("site_id", "other");
        o.put("duration", "00:01:00");
        return o;
    }

    /** 往 store 里塞 n 条记录，返回 id 列表（每次 add 落盘 1 次） */
    static List<String> seed(Store store, int n, String tag) throws Exception {
        List<String> ids = new ArrayList<String>();
        for (int i = 1; i <= n; i++) {
            winRenameFix();
            JSONObject o = rec("http://cdn.example.com/vod/" + tag + i + ".mp4", "测试片 " + tag + i);
            store.add(o);
            ids.add(String.valueOf(o.optInt("id")));
        }
        return ids;
    }

    /** 在快照里按 id 找记录 */
    static JSONObject byId(JSONArray arr, String id) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && String.valueOf(o.optInt("id")).equals(id)) return o;
        }
        return null;
    }

    static String readAll(File f) throws Exception {
        if (!f.exists()) return "<missing>";
        InputStream is = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    public static void main(String[] args) throws Exception {
        dir = new File(System.getProperty("java.io.tmpdir"),
                "castlist_store_test_" + System.currentTimeMillis());
        dir.mkdirs();
        Context ctx = new Context(dir);
        Store store = Store.getInstance(ctx);

        // ---------- 造 20 条记录 ----------
        List<String> ids = seed(store, 20, "a");
        ok("setup: 20 records", store.size() == 20, "size=" + store.size());

        // ---------- 1) 同一 rev 下 all() 复用同一份快照 ----------
        JSONArray s1 = store.all();
        JSONArray s2 = store.all();
        ok("all() reuses one snapshot instance", s1 == s2, "sameInstance=" + (s1 == s2));
        ok("snapshot has 20 items", s1.length() == 20, "len=" + s1.length());

        // ---------- 2) 写入后快照换新、rev 递增 ----------
        long revBefore = store.revision();
        winRenameFix();
        store.setFavorite(ids.get(0), true);
        long revAfterWrite = store.revision();
        JSONArray s3 = store.all();
        ok("revision +1 after write", revAfterWrite == revBefore + 1, revBefore + " -> " + revAfterWrite);
        ok("snapshot replaced after write", s3 != s1, "sameInstance=" + (s3 == s1));
        JSONObject fav = byId(s3, ids.get(0));
        ok("favorite visible in new snapshot", fav != null && fav.optBoolean("favorite", false),
                fav == null ? "record missing" : "favorite=" + fav.optBoolean("favorite", false));

        // ---------- 3) 批量删 20 条 = 1 次落盘 ----------
        Log.saveCalls = 0;
        winRenameFix();
        int removed = store.deleteIds(ids);
        ok("deleteIds removed 20 records", removed == 20, "removed=" + removed);
        ok("deleteIds = ONE save (v26 P4-4)", Log.saveCalls == 1, "saveCalls=" + Log.saveCalls);

        // ---------- 4) 单次落盘写出的磁盘内容完整 ----------
        String disk = readAll(new File(dir, "cast_playlist.json"));
        ok("disk file complete after one save", disk.trim().equals("[]"), "disk=" + disk.trim());
        ok("store empty after delete", store.size() == 0, "size=" + store.size());
        JSONArray s4 = store.all();
        ok("snapshot empty after delete", s4.length() == 0, "len=" + s4.length());
        ok("revision +1 after batch delete", store.revision() == revAfterWrite + 1,
                revAfterWrite + " -> " + store.revision());

        // ---------- 5) 对照组：逐条 delete() = 20 次落盘（改前的清理行为） ----------
        List<String> ids2 = seed(store, 20, "b");
        Log.saveCalls = 0;
        for (int i = 0; i < ids2.size(); i++) {
            winRenameFix();
            store.delete(ids2.get(i));
        }
        ok("legacy per-record delete = 20 saves", Log.saveCalls == 20, "saveCalls=" + Log.saveCalls);

        // ---------- 6) v29 P4-2 的前提：落盘失败时 deleteIds 返回 0、记录全部回滚、rev 不变 ----------
        // 这条断言是 build 140 的 P4-2 修复（ensureSpace 只在 n>0 时才移除 jobs 状态）的依据：
        // 只有确认「落盘失败 → 返回 0 且记录原样还在」，才能用 n>0 作为移除 job 状态的闸门。
        List<String> ids3 = seed(store, 5, "c");
        int sizeBeforeFail = store.size();
        long revBeforeFail = store.revision();
        // 让索引文件路径被一个同名目录占住 → tmp.renameTo(file) 必然失败（Windows / Linux 同理）→ save() 失败
        File idx = new File(dir, "cast_playlist.json");
        if (idx.exists()) idx.delete();
        idx.mkdirs();
        int removedFail = store.deleteIds(ids3);
        ok("save 失败时 deleteIds 返回 0", removedFail == 0, "removed=" + removedFail);
        ok("save 失败时记录全部回滚", store.size() == sizeBeforeFail,
                "size=" + store.size() + " before=" + sizeBeforeFail);
        ok("save 失败时 rev 不变", store.revision() == revBeforeFail,
                revBeforeFail + " -> " + store.revision());
        ok("save 失败时 lastSaveOk=false", !store.lastSaveOk(), "lastSaveOk=" + store.lastSaveOk());
        // 收尾：撤掉占位目录，不影响后续
        if (idx.exists()) idx.delete();

        // ---------- 7) build 147 (OPT-04): setFavoriteBatch 批量切换收藏 = 1 次落盘 ----------
        List<String> ids4 = seed(store, 5, "d");
        Log.saveCalls = 0;
        winRenameFix();
        List<String> done = store.setFavoriteBatch(ids4.subList(0, 3), true);
        ok("setFavoriteBatch 返回生效 id 数=3", done.size() == 3, "done=" + done.size());
        ok("setFavoriteBatch = ONE save (OPT-04)", Log.saveCalls == 1, "saveCalls=" + Log.saveCalls);
        JSONArray s5 = store.all();
        boolean allFav = true, dateOk = true;
        for (int i = 0; i < 3; i++) {
            JSONObject o = byId(s5, ids4.get(i));
            if (o == null || !o.optBoolean("favorite", false)) allFav = false;
            if (o == null || o.optString("fav_date", "").isEmpty()) dateOk = false;
        }
        ok("setFavoriteBatch 3 条全部 favorite=true", allFav, "ids=" + ids4.subList(0, 3));
        ok("setFavoriteBatch 写入 fav_date", dateOk, "");
        JSONObject untouched = byId(s5, ids4.get(3));
        ok("setFavoriteBatch 不改未命中记录", untouched != null && !untouched.optBoolean("favorite", false), "");
        // 取消收藏同样一次落盘（命中即重写，与逐条 setFavorite 的口径一致）
        Log.saveCalls = 0;
        winRenameFix();
        List<String> off = store.setFavoriteBatch(ids4, false);
        ok("setFavoriteBatch 取消收藏 5 条 = ONE save", off.size() == 5 && Log.saveCalls == 1,
                "done=" + off.size() + " saveCalls=" + Log.saveCalls);

        // 落盘失败 → 返回空列表、全部回滚、rev 不变
        int sizeBeforeFavFail = store.size();
        long revBeforeFavFail = store.revision();
        File idx2 = new File(dir, "cast_playlist.json");
        if (idx2.exists()) idx2.delete();
        idx2.mkdirs();
        List<String> failIds = store.setFavoriteBatch(ids4, true);
        ok("save 失败时 setFavoriteBatch 返回空", failIds.size() == 0, "done=" + failIds.size());
        ok("save 失败时 setFavoriteBatch rev 不变", store.revision() == revBeforeFavFail,
                revBeforeFavFail + " -> " + store.revision());
        ok("save 失败时 setFavoriteBatch 记录不变", store.size() == sizeBeforeFavFail, "size=" + store.size());
        JSONArray s6 = store.all();
        boolean rolled = true;
        for (int i = 0; i < 5; i++) {
            JSONObject o = byId(s6, ids4.get(i));
            if (o != null && o.optBoolean("favorite", false)) rolled = false;
        }
        ok("save 失败时 setFavoriteBatch 收藏回滚", rolled, "");
        if (idx2.exists()) idx2.delete();

        // ---------- 8) build 154 (N-2): 重复 id 不虚高 + 回滚恢复到本轮之前的原值 ----------
        List<String> ids5 = seed(store, 3, "e");
        List<String> dup = new ArrayList<String>();
        dup.add(ids5.get(0));
        dup.add(ids5.get(1));
        dup.add(ids5.get(0));   // 同一 id 传两次（改前会被计成 3 条，实际只命中 2 条）
        Log.saveCalls = 0;
        winRenameFix();
        List<String> dupDone = store.setFavoriteBatch(dup, true);
        ok("N-2: 重复 id 只计一次（count 不虚高）", dupDone.size() == 2, "done=" + dupDone.size());
        ok("N-2: 重复 id 批次仍只落盘一次", Log.saveCalls == 1, "saveCalls=" + Log.saveCalls);
        JSONArray s7 = store.all();
        boolean dupFav = true;
        for (int i = 0; i < 2; i++) {
            JSONObject o = byId(s7, ids5.get(i));
            if (o == null || !o.optBoolean("favorite", false)) dupFav = false;
        }
        ok("N-2: 两条命中的记录都 favorite=true", dupFav, "");
        // 落盘失败 → 回滚：命中的记录都要回到「本轮之前」的原值
        List<String> ids6 = seed(store, 2, "f");
        List<String> dup2 = new ArrayList<String>();
        dup2.add(ids6.get(0));
        dup2.add(ids6.get(0));
        File idx3 = new File(dir, "cast_playlist.json");
        if (idx3.exists()) idx3.delete();
        idx3.mkdirs();
        List<String> dupFail = store.setFavoriteBatch(dup2, true);
        ok("N-2: 落盘失败时批次返回空", dupFail.size() == 0, "done=" + dupFail.size());
        JSONArray s8 = store.all();
        boolean rolledFav = true;
        for (int i = 0; i < 2; i++) {
            JSONObject o = byId(s8, ids6.get(i));
            if (o != null && o.optBoolean("favorite", false)) rolledFav = false;
        }
        ok("N-2: 落盘失败回滚后 favorite 恢复为 false", rolledFav, "");
        if (idx3.exists()) idx3.delete();

        System.out.println("---");
        System.out.println("passed=" + pass + " failed=" + fail);
        if (fail > 0) System.exit(1);
    }
}