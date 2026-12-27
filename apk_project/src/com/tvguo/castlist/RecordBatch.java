package com.tvguo.castlist;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * build 137: 「按记录 id 批量删除没有对应文件的历史条目」的纯逻辑。
 *
 * 背景（用户反馈 2026-12-28）：播放列表里堆着大量**没下载过**的投屏历史，
 * 而管理页只列已下载的文件 ⇒ 这些「没视频的列表项」在管理页里根本看不见，
 * 只能回到播放列表一条条点 ✕ 删除，很费事。现有批量删除接口
 * （/api/deletebatchpreview、/api/deletebatchfull）都按**文件名**工作，
 * 删不了「只有记录、没有文件」的条目 —— 这才是要补的那块。
 *
 * 口径（重要，不能含糊）：
 *   ① 只删**没有对应文件**的记录 —— 有文件的记录一律跳过并回报，绝不「顺手把视频文件也删了」；
 *   ② 收藏不额外保护：用户主动勾选即同意删除（与既有 /api/deletefull 级联删记录的口径一致），
 *      但预览会报出收藏条数，确认框里说清楚；
 *   ③ 单次请求最多 MAX_IDS 个 id，避免超大请求把整张记录表刷一遍。
 *
 * 纯静态、无 Android 依赖 —— 可直接在 JVM 单测里跑（tests/RecordBatchTest.java）。
 */
public final class RecordBatch {

    /** 单次批量删除的 id 上限（超过就截断）。 */
    public static final int MAX_IDS = 500;

    private RecordBatch() { }

    /**
     * 解析 ids=1,2,3 —— 只留纯数字 id，去重且保持原顺序。
     * 非数字/空串直接丢弃：id 会进记录查找与文件名计算，任何非数字都可能是路径或注入尝试。
     */
    public static List<String> parseIds(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw == null || raw.isEmpty()) return out;
        Set<String> seen = new LinkedHashSet<String>();
        String[] parts = raw.split(",");
        for (int i = 0; i < parts.length; i++) {
            String s = parts[i] == null ? "" : parts[i].trim();
            if (s.isEmpty()) continue;
            boolean digits = true;
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                if (c < '0' || c > '9') { digits = false; break; }
            }
            if (!digits) continue;
            if (s.length() > 9) continue;   // id 不可能这么大，挡掉异常值
            if (!seen.add(s)) continue;     // 去重
            out.add(s);
            if (out.size() >= MAX_IDS) break;
        }
        return out;
    }

    /** 可删的：ids 里**不在** withFile 中的那些（没有对应文件）。 */
    public static List<String> deletable(List<String> ids, Set<String> withFile) {
        List<String> out = new ArrayList<String>();
        if (ids == null) return out;
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            if (withFile != null && withFile.contains(id)) continue;
            out.add(id);
        }
        return out;
    }

    /** 被跳过的：ids 里在 withFile 中的那些（磁盘上还有视频，保留）。 */
    public static List<String> skipped(List<String> ids, Set<String> withFile) {
        List<String> out = new ArrayList<String>();
        if (ids == null) return out;
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            if (withFile != null && withFile.contains(id)) out.add(id);
        }
        return out;
    }
}
