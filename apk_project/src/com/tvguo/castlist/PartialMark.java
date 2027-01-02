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
    /** build 169（v38 P1-07）：主标记无法创建时的兜底第二旁路标记后缀。 */
    public static final String SUFFIX2 = ".partial2";

    private PartialMark() { }

    /** 成品文件名 → 主标记文件名；空名返回 ""。 */
    public static String markerName(String fileName) {
        if (fileName == null || fileName.isEmpty()) return "";
        return fileName + SUFFIX;
    }

    /** 成品文件名 → 兜底标记文件名（主标记写失败时用）；空名返回 ""。 */
    public static String markerName2(String fileName) {
        if (fileName == null || fileName.isEmpty()) return "";
        return fileName + SUFFIX2;
    }

    /** 是否为本服务约定的完整性标记（主/备任一；必须「有主名」，纯后缀不算）。 */
    public static boolean isMarker(String name) {
        return isMarker2(name) || isPrimaryMarker(name);
    }

    /** 是否为主标记（.partial）。 */
    private static boolean isPrimaryMarker(String name) {
        return name != null && name.length() > SUFFIX.length() && name.endsWith(SUFFIX);
    }

    /** 是否为兜底第二旁路标记（.partial2）。 */
    public static boolean isMarker2(String name) {
        return name != null && name.length() > SUFFIX2.length() && name.endsWith(SUFFIX2);
    }

    /** 标记文件名 → 对应的成品文件名（主/备均识别）；不是标记返回 ""。 */
    public static String fileNameOf(String markerName) {
        if (isPrimaryMarker(markerName)) {
            return markerName.substring(0, markerName.length() - SUFFIX.length());
        }
        return fileNameOf2(markerName);
    }

    /** 兜底标记文件名 → 对应的成品文件名；不是兜底标记返回 ""。 */
    public static String fileNameOf2(String markerName) {
        if (!isMarker2(markerName)) return "";
        return markerName.substring(0, markerName.length() - SUFFIX2.length());
    }
}
