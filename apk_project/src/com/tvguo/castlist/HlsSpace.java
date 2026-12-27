package com.tvguo.castlist;

/**
 * build 135（A 方案）：HLS 录制「剩余空间」估算。
 *
 * 背景（v26-P3-1 真机实测口径）：
 *   旧算法 = 「第 0 片大小 × (片数-1) × 1.2」，隐含假设「各分片等大」。
 *   2026-12-27 实测《抓特务》（1411 片）：第 0 片 9,949,015 B 比真实平均分片 6,681,735 B 大 49%，
 *   于是预检算出 16,831,731,744 B（15.68 GiB），而成片实际只有 9,428,125,928 B（8.78 GiB），
 *   预检误差 +78.5%，远超 ≤30% 的口径，直接导致 ensureSpace 误删 14 个旧文件（约 10.5GB）才放行。
 *
 * A 方案：改用「前 N 片实测均值外推 + 1.1 安全余量」。
 *   均值对单片离群值不敏感（离群片权重 1/20），余量由 1.2 降到 1.1 后，
 *   同一片源估算出 10,473,685,980 B，误差 +11.1%（≤30% 达标）；
 *   「空间根本不够就别开始录、别留半截残片」的原语义保留——只是判据更准，不是更松。
 *
 * 纯静态、无 Android 依赖 —— 可直接在 JVM 单测里跑（tests/HlsSpaceTest.java）。
 */
public final class HlsSpace {

    /** 采样片数：取前 N 片实测均值外推。 */
    public static final int ESTIMATE_SAMPLES = 20;

    /** 安全余量 1.1（分子/分母，整数运算避免浮点误差）。 */
    public static final int MARGIN_NUM = 11;
    public static final int MARGIN_DEN = 10;

    private HlsSpace() { }

    /**
     * 采到多少片之后做一次估算。
     * 长流（片数 &gt; 采样上限）：采满 20 片即估。
     * 短流（片数 ≤ 20）：采到一半即可先验预检——否则要等最后一片才估，毫无意义。
     */
    public static int samplesRequired(int segCount) {
        if (segCount <= 1) return 1;
        if (segCount > ESTIMATE_SAMPLES) return ESTIMATE_SAMPLES;
        return Math.max(1, segCount / 2);
    }

    /** 前 sampleCount 片的实测平均分片大小（向下取整；无有效样本返回 0）。 */
    public static long averageSize(long sampleSum, int sampleCount) {
        if (sampleCount <= 0 || sampleSum <= 0) return 0;
        return sampleSum / sampleCount;
    }

    /**
     * 剩余需求 = 前 sampleCount 片实测均值 × 剩余片数 × 1.1（向上取整）。
     * remainingSegments 是「还没下载的片数」，不含已落盘的片。
     * 全程整数运算 + 溢出保护：异常源站不会让 need 变成负数或回绕。
     */
    public static long estimateRemaining(long sampleSum, int sampleCount, int remainingSegments) {
        if (remainingSegments <= 0 || sampleCount <= 0) return 0;
        long avg = averageSize(sampleSum, sampleCount);
        if (avg <= 0) return 0;
        if (avg > Long.MAX_VALUE / remainingSegments) return Long.MAX_VALUE;
        long product = avg * remainingSegments;
        long q = product / MARGIN_DEN;
        long r = product % MARGIN_DEN;
        if (q > Long.MAX_VALUE / MARGIN_NUM) return Long.MAX_VALUE;
        return q * MARGIN_NUM + (r * MARGIN_NUM + MARGIN_DEN - 1) / MARGIN_DEN;
    }

    /** 整片预计体积（已落盘 + 剩余需求）——用于日志与误差口径核对。 */
    public static long projectTotal(long writtenSoFar, long need) {
        if (need <= 0) return writtenSoFar;
        if (writtenSoFar > Long.MAX_VALUE - need) return Long.MAX_VALUE;
        return writtenSoFar + need;
    }
}
