import com.tvguo.castlist.mobile.SearchFilter;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * build 138 回归：手机端搜索页筛选逻辑（SearchFilter）。
 *
 * 重点覆盖 build 138 修的 bug：build 80 时代手机端「必须输入关键词才出结果」，
 * 空关键词时整页空白、三个筛选按钮全部失效；现在改成与网页端同口径
 * —— 空关键词 = 文本匹配全部通过（显示当前全部记录），再叠加下载状态筛选。
 */
public class SearchFilterTest {
    static int pass = 0, fail = 0;
    static void ok(String n, boolean c, String d) {
        if (c) { pass++; System.out.println("PASS " + n + ((d == null || d.isEmpty()) ? "" : " (" + d + ")")); }
        else { fail++; System.out.println("FAIL " + n + " " + (d == null ? "" : d)); }
    }

    public static void main(String[] args) throws Exception {
        // 1) 关键词归一化
        ok("norm 去空白+小写", "abc".equals(SearchFilter.norm("  ABC ")), SearchFilter.norm("  ABC "));
        ok("norm null → 空串", SearchFilter.norm(null).isEmpty(), "");

        // 2) 空关键词 → 文本匹配全部通过（build 138 的核心修复）
        ok("空关键词文本匹配通过", SearchFilter.textOk("#12 某视频 site 2026-01-01 a.mp4", ""), "");
        ok("空关键词(null)通过", SearchFilter.textOk("x", null), "");
        ok("有关键词时命中", SearchFilter.textOk("#12 某视频", "某视频"), "");
        ok("有关键词时不命中", !SearchFilter.textOk("#12 某视频", "不存在"), "");

        // 3) 下载状态筛选
        ok("all 两种都通过", SearchFilter.statusOk("all", true) && SearchFilter.statusOk("all", false), "");
        ok("dl 只留有文件的", SearchFilter.statusOk("dl", true) && !SearchFilter.statusOk("dl", false), "");
        ok("nodl 只留没文件的", !SearchFilter.statusOk("nodl", true) && SearchFilter.statusOk("nodl", false), "");

        // 4) 文件名口径（与服务端批量删、列表「已下载」判定同源）
        JSONObject r1 = new JSONObject();
        r1.put("id", 5); r1.put("title", "测试片名"); r1.put("file", "dl/测试片名 (2).mp4");
        ok("file 字段取 basename", "测试片名 (2).mp4".equals(SearchFilter.fileName(r1)), SearchFilter.fileName(r1));
        JSONObject r1b = new JSONObject();
        r1b.put("id", 5); r1b.put("title", "x"); r1b.put("file", "a\\b.mp4");
        ok("file 字段去路径(含反斜杠)", "b.mp4".equals(SearchFilter.fileName(r1b)), SearchFilter.fileName(r1b));
        JSONObject r2 = new JSONObject();
        r2.put("id", 6); r2.put("title", "a/b:c");
        ok("无 file 字段回退标题规则", "a_b_c.mp4".equals(SearchFilter.fileName(r2)), SearchFilter.fileName(r2));
        ok("null 记录安全", "video.mp4".equals(SearchFilter.fileName(null)), "");

        // 5) haystack 覆盖各匹配字段
        JSONObject r3 = new JSONObject();
        r3.put("id", 7); r3.put("title", "北京相声大赛"); r3.put("site_id", "site_x");
        r3.put("record_date", "2026-12-06"); r3.put("file", "x.mp4");
        String hay = SearchFilter.haystack(r3, SearchFilter.fileName(r3));
        ok("haystack 含 #编号", hay.contains("#7"), hay);
        ok("haystack 含标题", hay.contains("北京相声大赛"), hay);
        ok("haystack 含站点", hay.contains("site_x"), hay);
        ok("haystack 含日期", hay.contains("2026-12-06"), hay);
        ok("haystack 含文件名", hay.contains("x.mp4"), hay);
        ok("haystack 已小写化", hay.equals(hay.toLowerCase(Locale.ROOT)), hay);
        ok("haystack null 记录安全", SearchFilter.haystack(null, null).isEmpty(), "");

        // 6) counts 三档统计
        List<JSONObject> recs = new ArrayList<JSONObject>();
        recs.add(r3);
        JSONObject r4 = new JSONObject(); r4.put("id", 8); r4.put("title", "没文件的"); recs.add(r4);
        JSONObject r5 = new JSONObject(); r5.put("id", 9); r5.put("title", "北京相声第二场"); recs.add(r5);
        Set<String> files = new HashSet<String>();
        files.add("x.mp4");
        int[] c = SearchFilter.counts(recs, files, "");
        ok("counts 空词=全量分布", c[0] == 3 && c[1] == 1 && c[2] == 2, c[0] + "/" + c[1] + "/" + c[2]);
        int[] c2 = SearchFilter.counts(recs, files, "北京");
        ok("counts 按关键词收窄", c2[0] == 2 && c2[1] == 1 && c2[2] == 1, c2[0] + "/" + c2[1] + "/" + c2[2]);
        int[] c3 = SearchFilter.counts(recs, files, "zzz");
        ok("counts 无命中全 0", c3[0] == 0 && c3[1] == 0 && c3[2] == 0, c3[0] + "/" + c3[1] + "/" + c3[2]);
        ok("counts null 列表安全", SearchFilter.counts(null, files, "")[0] == 0, "");
        ok("counts null 文件表安全", SearchFilter.counts(recs, null, "")[1] == 0, "");

        // 7) build 139：可勾选数与全选
        ok("selectableCount 只算没文件的", SearchFilter.selectableCount(recs, files) == 2, "" + SearchFilter.selectableCount(recs, files));
        ok("selectableCount null 列表安全", SearchFilter.selectableCount(null, files) == 0, "");
        int[] ids = SearchFilter.selectableIds(recs, files, 500);
        ok("selectableIds 只给没文件的", ids.length == 2 && ids[0] == 8 && ids[1] == 9, java.util.Arrays.toString(ids));
        ok("selectableIds 上限截断", SearchFilter.selectableIds(recs, files, 1).length == 1, "");
        ok("selectableIds 全部没文件时全选", SearchFilter.selectableIds(recs, new HashSet<String>(), 500).length == 3, "");
        ok("selectableIds null 列表安全", SearchFilter.selectableIds(null, files, 500).length == 0, "");

        System.out.println("---");
        System.out.println("SearchFilterTest: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
