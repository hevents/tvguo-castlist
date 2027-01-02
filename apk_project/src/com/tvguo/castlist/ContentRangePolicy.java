package com.tvguo.castlist;

/**
 * build 167（v38 评审 P1-02）：Content-Range 总长 `*` 与 getLen/lenUnknown 判定纯逻辑（无 Android 依赖）。
 *
 * 规则：
 *   - 仅「非 206（200 全量）且 Content-Length 存在」可写 getLen；206 一律不写 getLen；
 *   - 206 的 Content-Range 总长 <= 0（`*`/缺失）→ crTotalUnknown，绝不据此清 lenUnknown（V03 保持 partial）；
 *   - 数字总长（>0）→ 按 crTotal 进入补齐循环（V06）；
 *   - 进度分母：206 数字总长 > 200 全量 Content-Length > 既有总长，绝不用区间长度冒充未知总长。
 */
public final class ContentRangePolicy {

    private ContentRangePolicy() { }

    /** 206 响应总长是否未知（`*`/缺失）。 */
    public static boolean totalUnknown(boolean is206, long crTotal) {
        return is206 && crTotal <= 0;
    }

    /** 是否允许写 getLen：仅 200 全量（非 206）且 base==0 且 Content-Length > 0。 */
    public static boolean shouldWriteGetLen(boolean is206, long base, long contentLength) {
        return !is206 && base == 0 && contentLength > 0;
    }

    /** 是否可用 getLen 的清 lenUnknown 捷径：仅 200 全量、未标 crTotalUnknown、total >= getLen。 */
    public static boolean canClearLenUnknownByGetLen(boolean crTotalUnknown, boolean is206,
                                                     long getLen, long total, long crTotal) {
        if (crTotalUnknown) return false;
        if (is206) return false;
        if (crTotal > 0) return false;
        if (getLen <= 0) return false;
        return total >= getLen;
    }

    /** 是否应转入按数字总长补齐循环。 */
    public static boolean fillByCrTotal(boolean crTotalUnknown, long crTotal) {
        return !crTotalUnknown && crTotal > 0;
    }

    /** 进度分母 / job.total：206 数字总长优先；200 全量用 base+Content-Length；206 未知用既有 total，绝不伪造。 */
    public static long progressDenominator(boolean is206, long crTotal, long contentLength, long base, long prevTotal) {
        if (crTotal > 0) return crTotal;
        if (!is206 && contentLength > 0) return base + contentLength;
        return prevTotal > 0 ? prevTotal : 0;
    }
}
