package com.tvguo.castlist.mobile;

import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * build 138: 搜索页「关键词 + 下载状态」筛选逻辑（纯函数，无 Android 依赖，可 JVM 单测）。
 *
 * 口径与网页端 apk_project/assets/ui/index.html 完全一致：
 *   文本匹配：关键词为空 → 全部通过；非空 → 在「#编号 标题 站点 日期 文件名」里做 contains。
 *             build 138 修的就是这一点：build 80 时代手机搜索页「必须输入关键词才出结果」，
 *             于是空关键词时列表整页空白，三个筛选按钮也跟着全部失效。
 *   状态筛选：all / dl / nodl，按「电视果磁盘上有没有对应文件」判定 —— 与服务端批量删同口径。
 */
public final class SearchFilter {

    public static final String ALL = "all";
    public static final String DL = "dl";
    public static final String NODL = "nodl";

    private SearchFilter() { }

    /** 关键词归一化：去空白 + 小写（空串代表「不做文本过滤」） */
    public static String norm(String q) {
        return q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
    }

    /** 检索拼接串：#编号 标题 站点 日期 文件名（与网页端 data-search 同口径，小写） */
    public static String haystack(JSONObject r, String fileName) {
        if (r == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("#").append(r.optInt("id", -1)).append(' ')
          .append(r.optString("title", "")).append(' ')
          .append(r.optString("site_id", "")).append(' ')
          .append(r.optString("record_date", "")).append(' ')
          .append(fileName == null ? "" : fileName);
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    /** 文本匹配：关键词为空 → 全部通过（网页端是 !q || indexOf(q)>=0，这里同口径） */
    public static boolean textOk(String hayLower, String qNorm) {
        if (qNorm == null || qNorm.isEmpty()) return true;
        return hayLower != null && hayLower.contains(qNorm);
    }

    /** 下载状态筛选：hasFile = 磁盘上有没有对应文件 */
    public static boolean statusOk(String mode, boolean hasFile) {
        if (DL.equals(mode)) return hasFile;
        if (NODL.equals(mode)) return !hasFile;
        return true;
    }

    /**
     * 记录实际落盘的文件名（与电视果 WebServer.recFileName 同口径）。
     * 取 basename 防路径穿越；旧记录没有 file 字段时回退到标题规则。
     */
    public static String fileName(JSONObject r) {
        if (r == null) return "video.mp4";
        String f = r.optString("file", "");
        if (f != null && !f.isEmpty()) {
            int i = Math.max(f.lastIndexOf('/'), f.lastIndexOf('\\'));
            return i >= 0 ? f.substring(i + 1) : f;
        }
        return safeFilename(r.optString("title", "video")) + ".mp4";
    }

    /** build 147 (OPT-06): 文件名净化正则预编译（与电视果 WebServer.SAFE_FILENAME_PATTERN 同口径）。 */
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("[\\\\/:*?\"<>|\\r\\n]");

    /** 与电视果 WebServer.safeFilename 完全一致，用于反查下载文件名 */
    public static String safeFilename(String s) {
        if (s == null || s.isEmpty()) s = "video";
        String cleaned = SAFE_FILENAME_PATTERN.matcher(s).replaceAll("_").trim();
        if (cleaned.length() > 80) cleaned = cleaned.substring(0, 80);
        return cleaned;
    }

    /**
     * 统计三档条数（按当前关键词口径）：{全部, 已下载, 未下载}。
     * files = 电视果磁盘上的文件名集合（键与 fileName(r) 一致）。
     * 关键词为空时返回片库全量分布：全部 / 有文件 / 没文件。
     */
    public static int[] counts(List<JSONObject> recs, Set<String> files, String qNorm) {
        int[] out = new int[3];
        if (recs == null) return out;
        for (int i = 0; i < recs.size(); i++) {
            JSONObject r = recs.get(i);
            if (!textOk(haystack(r, fileName(r)), qNorm)) continue;
            out[0]++;
            if (files != null && files.contains(fileName(r))) out[1]++; else out[2]++;
        }
        return out;
    }

    /**
     * build 139: 当前结果里「电视果上没有对应文件」= 可勾选做批量删的条目数。
     * 有文件的条目一律不给勾选框，批量删因此永远碰不到已下载的视频。
     */
    public static int selectableCount(List<JSONObject> recs, Set<String> files) {
        if (recs == null) return 0;
        int n = 0;
        for (int i = 0; i < recs.size(); i++) {
            JSONObject r = recs.get(i);
            if (r == null) continue;
            if (files == null || !files.contains(fileName(r))) n++;
        }
        return n;
    }

    /**
     * build 139: 全选 —— 取当前结果里可勾选条目的记录 id（保持原顺序，上限 maxIds）。
     * 与服务端 RecordBatch 的单次上限 500 对齐；返回空数组 = 当前没有可勾选的条目。
     */
    public static int[] selectableIds(List<JSONObject> recs, Set<String> files, int maxIds) {
        if (recs == null) return new int[0];
        List<Integer> tmp = new ArrayList<Integer>();
        for (int i = 0; i < recs.size() && tmp.size() < maxIds; i++) {
            JSONObject r = recs.get(i);
            if (r == null) continue;
            int id = r.optInt("id", -1);
            if (id <= 0) continue;
            if (files != null && files.contains(fileName(r))) continue;   // 有文件的不给选
            tmp.add(id);
        }
        int[] out = new int[tmp.size()];
        for (int i = 0; i < tmp.size(); i++) out[i] = tmp.get(i);
        return out;
    }
}
