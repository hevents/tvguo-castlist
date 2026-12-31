package com.tvguo.castlist;

/**
 * build 158（v37 评审 P0-01）：空间清理的「能不能清」判定（纯函数，可 JVM 单测）。
 *
 * 旧实现 ensureSpace 的删除循环是「先删后判」：循环里边删边看 avail 够不够，删到底仍不够才
 * 返回 false —— 用户为一次注定失败的下载付出了不可逆代价（旧片与历史记录被级联删掉）。
 * 现在：删之前先把「可用 + 可回收」加总，仍凑不够 required + reserve 就一个文件都不删、直接拒绝；
 * 只有「可回收量确实够」时才进入删除循环，且循环仍会在够的第一时间停下。
 */
public final class SpaceGuard {

    private SpaceGuard() { }

    /** 可回收量按非负算（坏数据防御）。 */
    public static long reclaimable(long raw) {
        return raw > 0 ? raw : 0;
    }

    /**
     * 可用 + 可回收 是否足以覆盖 required + reserve。
     * false = 清理这些文件也无济于事 → 调用方必须一个文件都不删、直接返回失败。
     *
     * @param avail       当前可用字节
     * @param reclaimable 允许清理的文件总字节（已排除收藏 / 在途 / 正在用）
     * @param required    本次下载需要占用（&lt;=0 按 0 算）
     * @param reserve     预留水位
     */
    public static boolean canReach(long avail, long reclaimable, long required, long reserve) {
        long r = reclaimable(reclaimable);
        long need = (required > 0) ? required : 0;
        long res = (reserve > 0) ? reserve : 0;
        if (need > Long.MAX_VALUE - res) return false;
        long total = need + res;
        if (avail >= total) return true;
        return r >= total - avail; // 等价于 avail + r >= total，避免相加溢出
    }

    /**
     * 还差多少字节（positive = 可回收量不够的缺口；0 = 可回收量刚好/足够）。
     * 只用于日志与提示，不参与判定。
     */
    public static long shortfall(long avail, long reclaimable, long required, long reserve) {
        long r = reclaimable(reclaimable);
        long need = (required > 0) ? required : 0;
        long res = (reserve > 0) ? reserve : 0;
        if (need > Long.MAX_VALUE - res) return Long.MAX_VALUE;
        long total = need + res;
        long have = (avail > Long.MAX_VALUE - r) ? Long.MAX_VALUE : avail + r;
        return have >= total ? 0 : total - have;
    }
}
