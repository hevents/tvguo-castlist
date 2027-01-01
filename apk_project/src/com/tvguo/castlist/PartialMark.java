package com.tvguo.castlist;

/**
 * build 157（v37 评审 P1-07）：完整性未验证标记（旁路文件）的命名规则。
 *
 * 背景：v7 起 `partial` 只存在于内存 job（`jobs` 表），服务一重建就消失——重启后
 * 同一份「长度未知、未通过校验」的成品会被当成「已保存」，管理页/手机/重播全部放行。
 * 修复：在成品旁边落一个零字节标记文件 `<成品文件名>.partial`，与成品生命周期绑定：
 *   - 下载结束仍无法确认完整性（job status=partial）→ 写标记；
 *   - 重新下载并通过校验（done）→ 删标记；
 *   - 成品被删除 → 连标记一起删；
 *   - 重试失败 / 中止 → 绝不碰标记（不能「自动升级为完整」）。
 *
 * 标记本身对列表 / WebDAV / /file/ / 统计不可见（isTransientFile 命中），
 * 也不参与空间清理（ensureSpace / cleanupStaleParts 显式跳过）。
 *
 * 纯静态、无 Android 依赖 —— 可直接在 JVM 单测里跑（tests/PartialMarkTest.java）。
 */
public final class PartialMark {

    /** 标记后缀。成品文件名 + 该后缀 = 标记文件名。 */
    public static final String SUFFIX = ".partial";

    private PartialMark() { }

    /** 成品文件名 → 标记文件名；空名返回 ""。 */
    public static String markerName(String fileName) {
        if (fileName == null || fileName.isEmpty()) return "";
        return fileName + SUFFIX;
    }

    /** 是否为本服务约定的完整性标记文件（必须是「有主名」的 .partial，纯 ".partial" 不算）。 */
    public static boolean isMarker(String name) {
        return name != null && name.length() > SUFFIX.length() && name.endsWith(SUFFIX);
    }

    /** 标记文件名 → 对应的成品文件名；不是标记返回 ""。 */
    public static String fileNameOf(String markerName) {
        if (!isMarker(markerName)) return "";
        return markerName.substring(0, markerName.length() - SUFFIX.length());
    }
}
