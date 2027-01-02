package com.tvguo.castlist;

/**
 * build 167（v38 评审 P1-01）：断点续传决策纯逻辑（无 Android 依赖，可 JVM 单测）。
 *
 * 把「入口断点 .rmeta + 远端探测 + 206 响应头」映射为 keep / discard / restart：
 *   - 入口：无 .rmeta、无强 ETag 且 Last-Modified 无已知总长、弱 ETag、长度变化 → 丢弃整份重下；
 *   - 已下满捷径：必须有可信依据 + 本次 206 回显同一校验器 + 起点 0 + 数字总长相等 + 前缀一致；
 *   - 206 响应：带 If-Range 时校验器回显必须一致，且（若都已知）Content-Range 总长 == .rmeta.len；
 *     同任务无校验器（R04）允许按 Content-Range 起点 + 数字总长逐轮补齐。
 */
public final class ResumePolicy {

    private ResumePolicy() { }

    /** 入口断点是否可用于续传（否则丢弃残片 + .rmeta 从 0 整份重下）。 */
    public static boolean entryUsable(boolean rmExists, String v, String k, long metaLen, long remoteLen) {
        if (!rmExists) return false;
        if (!EntityTrust.usable(v, k, metaLen)) return false;
        if (metaLen > 0 && remoteLen > 0 && metaLen != remoteLen) return false;
        return true;
    }

    /** 入口判定后应绑定的校验器类型（不可用返回 ""）。 */
    public static String boundKind(boolean usable, String v, String k) {
        return usable ? EntityTrust.kindOf(v, k) : "";
    }

    /** 「已下满」捷径放行：可信依据 + 206 + 回显一致 + 起点 0 + 数字总长 == remoteLen + 前缀一致。 */
    public static boolean shortcutAllowed(boolean hasTrustedMeta, boolean resp206, boolean echoMatch,
                                          long crStart, long crTotal, boolean prefixMatch, long remoteLen) {
        return hasTrustedMeta && resp206 && echoMatch && crStart == 0
                && crTotal > 0 && crTotal == remoteLen && prefixMatch;
    }

    /**
     * 收到 206 时是否可继续拼接（起点已由调用方校验）：
     *   - 未带 If-Range（同任务无校验器，R04）：允许，按 Content-Range 逐轮补齐；
     *   - 带 If-Range：校验器必须回显一致；且 metaLen 与数字 crTotal 都已知时必须相等。
     */
    public static boolean accept206(boolean sentIfRange, boolean echoMatch, long crTotal, long metaLen) {
        if (!sentIfRange) return true;
        if (!echoMatch) return false;
        if (metaLen > 0 && crTotal > 0 && crTotal != metaLen) return false;
        return true;
    }
}
