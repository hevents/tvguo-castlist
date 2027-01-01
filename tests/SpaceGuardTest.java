import com.tvguo.castlist.SpaceGuard;

/**
 * build 158 回归（v37 评审 P0-01）：空间清理「先判后删」的判定函数 SpaceGuard。
 *
 * 数值取自 v37 评审报告的场景（H01/H02/H03）与 build 158 之后的预期：
 *   H01  可用 600MiB、可回收 30×10MiB=300MiB、首轮要求 512MiB、HLS 预留 500MiB
 *        → 旧实现：先删 30 个（300MiB），900-512=388 < 500 仍不够 → 删完仍失败。
 *        → 新实现：canReach(600,300,512,500)=false → 一个都不删，直接失败。
 *   HLS 新首轮：required=0（只守预留线）→ canReach(600,300,0,500)=true → 不清理、照常开录。
 *   可回收够：avail 400MiB、可回收 300MiB、需求 100MiB、预留 500MiB → 400+300-100=600>=500 → true（进循环按需删）。
 *   可回收不够：avail 400MiB、可回收 50MiB、需求 100MiB、预留 500MiB → false。
 *
 * 运行（不依赖 Android SDK）：
 *   javac -encoding UTF-8 -d .temp/tests_space ^
 *     apk_project/src/com/tvguo/castlist/SpaceGuard.java tests/SpaceGuardTest.java
 *   java -cp .temp/tests_space SpaceGuardTest
 */
public class SpaceGuardTest {

    static int pass = 0, fail = 0;
    static final long M = 1024L * 1024L;

    static void ok(String name, boolean cond, String detail) {
        if (cond) { pass++; System.out.println("PASS " + name + (detail.isEmpty() ? "" : " (" + detail + ")")); }
        else { fail++; System.out.println("FAIL " + name + " " + detail); }
    }

    public static void main(String[] args) {
        // ---- H01：旧口径「先删后判」会删 30 个仍失败；新判定必须直接拒绝（一个都不删） ----
        ok("H01_refuse_without_delete", !SpaceGuard.canReach(600 * M, 300 * M, 512 * M, 500 * M), "600+300-512=388<500");
        ok("H01_shortfall_112MiB", SpaceGuard.shortfall(600 * M, 300 * M, 512 * M, 500 * M) == 112 * M,
                "" + SpaceGuard.shortfall(600 * M, 300 * M, 512 * M, 500 * M));

        // ---- 新首轮：required=0 只守预留线 → 600 可用已够 500 预留 → 通过，不清理 ----
        ok("new_first_round_passes", SpaceGuard.canReach(600 * M, 300 * M, 0, 500 * M), "600>=500");
        ok("new_first_round_zero_shortfall", SpaceGuard.shortfall(600 * M, 300 * M, 0, 500 * M) == 0, "");

        // ---- H02：实测外推 2596MiB，600 可用 + 300 可回收 → 拒（不删） ----
        ok("H02_refuse_without_delete", !SpaceGuard.canReach(600 * M, 300 * M, 2596 * M, 500 * M), "");
        // ---- H03：2000 可用 + 300 可回收、需求 2596、预留 500 → 2300 < 3096 → 拒（不删） ----
        ok("H03_refuse_without_delete", !SpaceGuard.canReach(2000 * M, 300 * M, 2596 * M, 500 * M), "");

        // ---- 可回收确实够：先进删除循环，按需删到够为止 ----
        ok("reclaim_enough_true", SpaceGuard.canReach(400 * M, 300 * M, 100 * M, 500 * M), "400+300-100=600>=500");
        ok("reclaim_enough_shortfall0", SpaceGuard.shortfall(400 * M, 300 * M, 100 * M, 500 * M) == 0, "");
        // 边界：avail 400 + 可回收 300 = 700；required+reserve 恰好 700 → 够；多 1 字节 → 不够
        ok("boundary_exact_true", SpaceGuard.canReach(400 * M, 300 * M, 200 * M, 500 * M), "700 == 200+500");
        ok("boundary_off_by_one_false", !SpaceGuard.canReach(400 * M, 300 * M, 200 * M + 1, 500 * M), "");

        // ---- 无需清理：avail 已覆盖 required+reserve ----
        ok("no_cleanup_needed", SpaceGuard.canReach(1000 * M, 0, 100 * M, 500 * M), "");
        ok("cleanup_needed_but_no_reclaimable", !SpaceGuard.canReach(100 * M, 0, 10 * M, 500 * M), "");

        // ---- 防御：负数与超大值 ----
        ok("negative_required_as_zero", SpaceGuard.canReach(500 * M, 0, -1, 500 * M), "");
        ok("negative_reclaimable_as_zero", !SpaceGuard.canReach(100 * M, -5 * M, 10 * M, 500 * M), "");
        ok("huge_required_no_overflow", !SpaceGuard.canReach(100 * M, 100 * M, Long.MAX_VALUE, 500 * M), "");
        ok("huge_reclaimable_ok", SpaceGuard.canReach(0, Long.MAX_VALUE, 1, 1), "");
        ok("shortfall_huge_required", SpaceGuard.shortfall(0, 0, Long.MAX_VALUE, 10) == Long.MAX_VALUE, "");

        // ---- 真机参考数据：1024《名侦探柯南：万圣节的新娘（国语）》成品 4,546,126,512 B（HLS） ----
        long k = 4546126512L;
        ok("record1024_fits_in_5GiB", SpaceGuard.canReach(5L * 1024 * 1024 * 1024, 0, k, 500 * M), "5GiB avail");
        ok("record1024_refused_on_1GiB", !SpaceGuard.canReach(1024L * M, 0, k, 500 * M), "1GiB avail, no reclaimable");

        System.out.println("---- " + (fail == 0 ? "ALL PASS" : "FAILED") + " pass=" + pass + " fail=" + fail + " ----");
        if (fail > 0) System.exit(1);
    }
}
