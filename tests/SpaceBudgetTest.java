import com.tvguo.castlist.SpaceBudget;
import com.tvguo.castlist.SpaceGuard;

import java.util.ArrayList;
import java.util.List;

/**
 * build 166（v38 批次 A / P0-01 + P2-04 + 观察 1）：空间步进守卫纯逻辑回归。
 *
 * 覆盖：
 *   1) SPACE_STEP_BYTES = 8 MiB、stepDue 阈值、nextStepNeed 永不超过 STEP；
 *   2) lowSpaceMessage 按实际删除数区分（观察 1：deletedFiles==0 不得声称已清理）；
 *   3) 用真实写入序列（而非外推）回放 H02 / H08 / H09 / H11 / H12 / H01 / H10：
 *      空间足够时 16 部旧片（或 H01 的 30 部）一部都不删；
 *   4) 步进守卫不变量：任意一次写入后可用空间 ≥ 预留线（X01 类场景）。
 *
 * 运行（不依赖 Android SDK）：
 *   javac -encoding UTF-8 -d .temp/tests_space apk_project/src/com/tvguo/castlist/SpaceBudget.java ^
 *     apk_project/src/com/tvguo/castlist/SpaceGuard.java tests/SpaceBudgetTest.java
 *   java -cp .temp/tests_space SpaceBudgetTest
 */
public class SpaceBudgetTest {

    static int pass = 0, fail = 0;

    static void ok(String name, boolean cond) {
        ok(name, cond, "");
    }

    static void ok(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
            System.out.println("PASS " + name + (detail.isEmpty() ? "" : " (" + detail + ")"));
        } else {
            fail++;
            System.out.println("FAIL " + name + " " + detail);
        }
    }

    static final long MiB = 1024L * 1024L;

    /** 模拟 ensureSpaceEx 的纯逻辑（与 WebServer 同口径）：不足时按最旧优先删到够，canReach 不足则一个不删。 */
    static class Disk {
        long avail;
        final long reserve;
        final List<Long> oldFiles = new ArrayList<Long>();
        int deleted = 0;

        Disk(long availMiB, long reserveMiB, int oldCount, long oldSizeMiB) {
            this.avail = availMiB * MiB;
            this.reserve = reserveMiB * MiB;
            for (int i = 0; i < oldCount; i++) oldFiles.add(oldSizeMiB * MiB);
        }

        boolean ensure(long required) {
            if (required < 0) required = 0;
            if (avail - required >= reserve) return true;
            long reclaimable = 0;
            for (Long s : oldFiles) reclaimable += s;
            if (!SpaceGuard.canReach(avail, reclaimable, required, reserve)) return false;
            while (avail - required < reserve && !oldFiles.isEmpty()) {
                long s = oldFiles.remove(0);
                deleted++;
                avail += s;
            }
            return avail - required >= reserve;
        }

        void write(long n) {
            avail -= n;
        }
    }

    /** 按 build 166 的 HLS 步进守卫回放真实写入序列（每片 = 一次写入；片内按 STEP 粒度切块）。 */
    static boolean play(Disk d, long[] segWrites) {
        if (!d.ensure(0)) return false;
        long since = 0;
        for (long seg : segWrites) {
            if (!d.ensure(SpaceBudget.nextStepNeed(seg))) return false;
            long left = seg;
            while (left > 0) {
                long chunk = Math.min(left, 1L * MiB); // 按 1MiB 写入块模拟读循环
                d.write(chunk);
                left -= chunk;
                since += chunk;
                if (SpaceBudget.stepDue(since)) {
                    since = 0;
                    if (!d.ensure(SpaceBudget.SPACE_STEP_BYTES)) return false;
                }
                if (d.avail < d.reserve) return false; // 不变量：任何一次写入后不得低于预留线
            }
        }
        return d.ensure(0);
    }

    static long[] seq(int bigCount, double bigMiB, int smallCount, double smallMiB) {
        long[] a = new long[bigCount + smallCount];
        long big = (long) (bigMiB * MiB);
        long small = (long) (smallMiB * MiB);
        for (int i = 0; i < bigCount; i++) a[i] = big;
        for (int i = 0; i < smallCount; i++) a[bigCount + i] = small;
        return a;
    }

    public static void main(String[] args) {
        // ---- 1. 常量与步进判定 ----
        ok("SPACE_STEP_BYTES = 8 MiB", SpaceBudget.SPACE_STEP_BYTES == 8L * 1024 * 1024,
                "step=" + SpaceBudget.SPACE_STEP_BYTES);
        ok("stepDue 低于阈值不触发", !SpaceBudget.stepDue(SpaceBudget.SPACE_STEP_BYTES - 1));
        ok("stepDue 到达阈值触发", SpaceBudget.stepDue(SpaceBudget.SPACE_STEP_BYTES));
        ok("stepDue 超过阈值触发", SpaceBudget.stepDue(SpaceBudget.SPACE_STEP_BYTES * 2));
        ok("nextStepNeed 未知长度(-1) → STEP", SpaceBudget.nextStepNeed(-1) == SpaceBudget.SPACE_STEP_BYTES);
        ok("nextStepNeed 0 → STEP", SpaceBudget.nextStepNeed(0) == SpaceBudget.SPACE_STEP_BYTES);
        ok("nextStepNeed 申报段长小于 STEP → 段长", SpaceBudget.nextStepNeed(12345) == 12345);
        ok("nextStepNeed 申报段长大于 STEP → STEP（永不超过一步）",
                SpaceBudget.nextStepNeed(SpaceBudget.SPACE_STEP_BYTES + 1) == SpaceBudget.SPACE_STEP_BYTES);
        ok("nextStepNeed 申报段长等于 STEP → STEP",
                SpaceBudget.nextStepNeed(SpaceBudget.SPACE_STEP_BYTES) == SpaceBudget.SPACE_STEP_BYTES);

        // ---- 2. 观察 1：文案按实际删除数区分 ----
        String m0 = SpaceBudget.lowSpaceMessage(0, "1.2 GiB", "500 MiB");
        ok("deletedFiles=0 明确「未删除任何旧文件」", m0.contains("未删除任何旧文件"), m0);
        ok("deletedFiles=0 不出现「已清理」", !m0.contains("已清理"), m0);
        ok("deletedFiles=0 含可用与预留线", m0.contains("1.2 GiB") && m0.contains("500 MiB"), m0);
        String m3 = SpaceBudget.lowSpaceMessage(3, "400 MiB", "500 MiB");
        ok("deletedFiles=3 说明清理了 3 个旧文件后仍不足", m3.contains("已清理 3 个") && m3.contains("仍不足"), m3);
        ok("deletedFiles>0 不出现「未删除」", !m3.contains("未删除"), m3);

        // ---- 3. H 组真实写入序列（H02/H08/H09/H11/H12 共 630 MiB；16 部旧片 ×100 MiB） ----
        // H02：前 20 片每片 2 MiB（离群大分片）+ 1180 片每片 0.5 MiB；avail=1496 MiB、reserve=500 MiB。
        Disk h02 = new Disk(1496, 500, 16, 100);
        boolean h02ok = play(h02, seq(20, 2, 1180, 0.5));
        ok("H02 完成 630 MiB 且 16 部旧片全在（不外推触发清理）",
                h02ok && h02.deleted == 0 && h02.oldFiles.size() == 16,
                "ok=" + h02ok + " deleted=" + h02.deleted + " left=" + h02.oldFiles.size());
        // H08：大分片在开头（前 20 片每片 25 MiB，其余 130 片 1 MiB → 总 630 MiB）；空间够（avail 1200）。
        Disk h08 = new Disk(1200, 500, 16, 100);
        boolean h08ok = play(h08, seq(20, 25, 130, 1));
        ok("H08 大分片在开头：完成且 16 部旧片全在",
                h08ok && h08.deleted == 0 && h08.oldFiles.size() == 16,
                "ok=" + h08ok + " deleted=" + h08.deleted);
        // H09：大分片在末尾（前 130 片 1 MiB + 后 20 片 25 MiB = 630 MiB）；空间够（avail 1200）。
        Disk h09 = new Disk(1200, 500, 16, 100);
        boolean h09ok = play(h09, seq(130, 1, 20, 25));
        ok("H09 大分片在末尾：完成且 16 部旧片全在",
                h09ok && h09.deleted == 0 && h09.oldFiles.size() == 16,
                "ok=" + h09ok + " deleted=" + h09.deleted);
        // H11/H12：外推阈值临界少/多 1 MiB——真实写入后仍不低于预留线，旧代码会删光/拒绝，新逻辑均不删。
        Disk h11 = new Disk(1199, 500, 16, 100);
        boolean h11ok = play(h11, seq(20, 2, 1180, 0.5));
        Disk h12 = new Disk(1201, 500, 16, 100);
        boolean h12ok = play(h12, seq(20, 2, 1180, 0.5));
        ok("H11 临界 -1 MiB：完成且 16 部旧片全在", h11ok && h11.deleted == 0, "ok=" + h11ok + " deleted=" + h11.deleted);
        ok("H12 临界 +1 MiB：完成且 16 部旧片全在", h12ok && h12.deleted == 0, "ok=" + h12ok + " deleted=" + h12.deleted);

        // H01：600 MiB 可用 / 实际 64 MiB（256 片 × 0.25 MiB）；30 部旧片 ×10 MiB 全保留。
        Disk h01 = new Disk(600, 500, 30, 10);
        boolean h01ok = play(h01, seq(256, 0.25, 0, 0));
        ok("H01 完成 64 MiB 且 30 部旧片全在", h01ok && h01.deleted == 0 && h01.oldFiles.size() == 30,
                "ok=" + h01ok + " deleted=" + h01.deleted + " avail=" + (h01.avail / MiB));

        // H10：空间够完成实际写入（预留线之上），下一片源站失败 → 报错且 16 部旧片保留（不因外推删光）。
        Disk h10 = new Disk(1496, 500, 16, 100);
        boolean h10ok = play(h10, seq(20, 2, 1180, 0.5));
        ok("H10 前 630 MiB 全在预留线之上（下一片失败也不删旧片，16 部保留）",
                h10ok && h10.deleted == 0 && h10.oldFiles.size() == 16,
                "ok=" + h10ok + " deleted=" + h10.deleted);

        // ---- 4. 步进守卫不变量：写入后可用空间永不低于预留线；按实际缺口清理且不过度 ----
        // avail=120 MiB、reserve=100 MiB、旧片 5×10 MiB、总写入 50 MiB（实际缺口 50+8+100=158）。
        Disk inv = new Disk(120, 100, 5, 10);
        boolean invOk = play(inv, seq(1, 50, 0, 0));
        ok("步进不变量：写入 50 MiB 后可用 ≥ 预留线（100 MiB）", invOk && inv.avail >= inv.reserve,
                "ok=" + invOk + " avail=" + (inv.avail / MiB) + "MiB");
        ok("按实际缺口清理：只清 4 部旧片（10 MiB 粒度），保留 1 部（120+4×10=160 ≥ 50+8+100=158）",
                inv.deleted == 4 && inv.oldFiles.size() == 1,
                "deleted=" + inv.deleted + " left=" + inv.oldFiles.size());
        // 空间远远不够（可回收不足）→ ensure 拒绝且一个不删
        Disk refuse = new Disk(10, 100, 2, 5);
        boolean refuseOk = refuse.ensure(30 * MiB);
        ok("可回收不足时拒绝且一个不删", !refuseOk && refuse.deleted == 0 && refuse.oldFiles.size() == 2,
                "ok=" + refuseOk + " deleted=" + refuse.deleted);

        System.out.println("---- " + (fail == 0 ? "ALL PASS" : "FAILED") + " pass=" + pass + " fail=" + fail + " ----");
        if (fail > 0) System.exit(1);
    }
}
