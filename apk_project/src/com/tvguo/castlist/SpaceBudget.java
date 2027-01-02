package com.tvguo.castlist;

/**
 * build 166（v38 评审 P0-01 / P2-04 / 观察 1）：空间步进守卫的纯逻辑。
 *
 * 旧实现：HLS 第 20 片按实测均值外推剩余总需求，直接把外推值当 required 触发清理；
 * 反例（H02）前 20 片是大离群分片，实际只需 590 MiB 却按 2,596 MiB 删除旧片。
 * 现在：不再外推；任何写入都按「真实下一批写入量」步进守卫——
 *   - 每次检查取 required = min(申报段长, SPACE_STEP_BYTES)（未知按 SPACE_STEP_BYTES）；
 *   - 两次检查之间最多写入 SPACE_STEP_BYTES 字节；
 *   - 收尾再做一次 required=0 复核，保证写入后可用空间仍不低于预留线。
 * 文案按 ensureSpaceEx 的实际删除数区分（观察 1：一个没删时不得声称「已清理旧记录」）。
 *
 * 纯静态、无 Android 依赖 —— 可直接在 JVM 单测里跑（tests/SpaceBudgetTest.java）。
 */
public final class SpaceBudget {

    /** 写入量步进阈值：每次校验为「下一整步」预留，两次检查之间最多写入这么多字节。 */
    public static final long SPACE_STEP_BYTES = 8L * 1024 * 1024;

    private SpaceBudget() { }

    /** 累计写入量是否到达步进阈值（到达即执行一次 ensureSpace(SPACE_STEP_BYTES) 并清零）。 */
    public static boolean stepDue(long sinceCheck) {
        return sinceCheck >= SPACE_STEP_BYTES;
    }

    /**
     * 本轮要写入的一批字节所对应的 required：
     * 已知申报段长时取 min(段长, STEP)，未知（<=0）取 STEP。
     * 永远不超过 STEP——「删多少只按实际要写的量」。
     */
    public static long nextStepNeed(long declaredLen) {
        if (declaredLen <= 0) return SPACE_STEP_BYTES;
        return Math.min(declaredLen, SPACE_STEP_BYTES);
    }

    /**
     * 空间不足的统一文案（观察 1）：
     *   deletedFiles == 0 → 明确「未删除任何旧文件」，不得出现「已清理旧记录」；
     *   deletedFiles > 0  → 说明实际清理了多少个未收藏旧文件及历史后仍不足。
     */
    public static String lowSpaceMessage(int deletedFiles, String availText, String reserveText) {
        if (deletedFiles <= 0) {
            return "空间不足：可用 " + availText + "，低于预留线 " + reserveText
                    + "，可回收空间不足；未删除任何旧文件";
        }
        return "空间不足：已清理 " + deletedFiles + " 个未收藏旧文件及对应历史后仍不足（可用 "
                + availText + "，预留线 " + reserveText + "）";
    }
}
