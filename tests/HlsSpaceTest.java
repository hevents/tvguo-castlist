import com.tvguo.castlist.HlsSpace;

/**
 * build 135 回归基线：HLS 剩余空间估算（A 方案）。
 *
 * 覆盖：
 *   1) 真机实测口径回归——《抓特务》（1411 片）按新公式估算误差 ≤30%（实测现场 +78.5% 不达标）；
 *   2) 旧公式在同片源仍超口径（证明这次改的正是那 78.5% 的来源）；
 *   3) 等大分片流的估算值精确可算；
 *   4) 采样片数门槛（长流 20 片 / 短流一半）；
 *   5) 溢出与非法输入保护（估算值不会回绕成负数或天文数字）。
 *
 * 运行（不依赖 Android SDK）：
 *   javac -encoding UTF-8 -d .temp/tests_hls ^
 *     apk_project/src/com/tvguo/castlist/HlsSpace.java tests/HlsSpaceTest.java
 *   java -cp .temp/tests_hls HlsSpaceTest
 */
public class HlsSpaceTest {

    static int pass = 0, fail = 0;

    static void ok(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
            System.out.println("PASS " + name + (detail.isEmpty() ? "" : " (" + detail + ")"));
        } else {
            fail++;
            System.out.println("FAIL " + name + " " + detail);
        }
    }

    /** 误差百分比（相对实际体积），保留 2 位小数 */
    static double errPct(long estimate, long actual) {
        if (actual <= 0) return 9999.0;
        return Math.round((estimate - actual) * 10000.0 / actual) / 100.0;
    }

    public static void main(String[] args) {
        // ---- 1. 真机实测口径回归：《抓特务》----
        final int SEG_COUNT = 1411;                       // 真机实测片数
        final long SEG0 = 9949015L;                       // 第 0 片实测 9,949,015 B（比均值大 49%）
        final long AVG = 6681735L;                        // 真实平均分片 6,681,735 B
        final long ACTUAL = 9428125928L;                  // 成片实际 9,428,125,928 B
        final double LIMIT = 30.0;                        // 口径：预检误差 ≤30%

        // 前 20 片：第 0 片离群，其余 19 片按真实均值
        long sampleSum = SEG0 + 19L * AVG;                // = 136,901,980
        int sampleCount = 20;
        int remaining = SEG_COUNT - sampleCount;          // = 1391

        long need = HlsSpace.estimateRemaining(sampleSum, sampleCount, remaining);
        long written = sampleSum;                        // 检查点已落盘字节
        long projected = HlsSpace.projectTotal(written, need);

        System.out.println("  [抓特务] sampleSum=" + sampleSum + " avg=" + HlsSpace.averageSize(sampleSum, sampleCount)
                + " remaining=" + remaining + " need=" + need + " projected=" + projected + " actual=" + ACTUAL);

        double eNeed = errPct(need, ACTUAL);
        double eProj = errPct(projected, ACTUAL);
        ok("抓特务 新公式·剩余需求误差 ≤30%", eNeed <= LIMIT, "err=" + eNeed + "%");
        ok("抓特务 新公式·整片预计误差 ≤30%", eProj <= LIMIT, "err=" + eProj + "%");
        ok("抓特务 新公式明显优于旧公式", eNeed < 30.0 && errPct(SEG0 * 1410L * 12L / 10L, ACTUAL) > LIMIT,
                "new=" + eNeed + "% old=" + errPct(SEG0 * 1410L * 12L / 10L, ACTUAL) + "%");

        // ---- 2. 旧公式在同片源超口径（现场值 ≈ +78.5%）----
        long oldNeed = SEG0 * 1410L * 12L / 10L;
        double eOld = errPct(oldNeed, ACTUAL);
        ok("旧公式口径复现 +78.5%±1", Math.abs(eOld - 78.5) <= 1.0, "err=" + eOld + "%");

        // ---- 3. 等大分片：估算值精确可算 ----
        long needEq = HlsSpace.estimateRemaining(20L * 1000000L, 20, 980);
        ok("等大分片估算精确", needEq == 1078000000L, "need=" + needEq);
        long needEq2 = HlsSpace.estimateRemaining(20L * 1000000L, 20, 981);
        ok("等大分片估算随余量线性", needEq2 == 1079100000L, "need=" + needEq2);

        // ---- 4. 采样门槛 ----
        ok("长流采 20 片", HlsSpace.samplesRequired(1411) == 20, "n=" + HlsSpace.samplesRequired(1411));
        ok("长流 100 片仍采 20", HlsSpace.samplesRequired(100) == 20, "n=" + HlsSpace.samplesRequired(100));
        ok("短流 20 片采一半", HlsSpace.samplesRequired(20) == 10, "n=" + HlsSpace.samplesRequired(20));
        ok("短流 10 片采一半", HlsSpace.samplesRequired(10) == 5, "n=" + HlsSpace.samplesRequired(10));
        ok("极短流 2 片采 1", HlsSpace.samplesRequired(2) == 1, "n=" + HlsSpace.samplesRequired(2));
        ok("单片流采 1", HlsSpace.samplesRequired(1) == 1, "n=" + HlsSpace.samplesRequired(1));

        // ---- 5. 溢出与非法输入 ----
        ok("无样本返回 0", HlsSpace.estimateRemaining(0, 0, 100) == 0, "");
        ok("余量 0 返回 0", HlsSpace.estimateRemaining(1000000, 20, 0) == 0, "");
        ok("负余量返回 0", HlsSpace.estimateRemaining(1000000, 20, -5) == 0, "");
        ok("均值不足 1B 返回 0", HlsSpace.estimateRemaining(1, 20, 100) == 0, "");
        long over = HlsSpace.estimateRemaining(Long.MAX_VALUE / 2, 1, 100);
        ok("乘法溢出返回 Long.MAX_VALUE", over == Long.MAX_VALUE, "v=" + over);
        long over2 = HlsSpace.estimateRemaining(Long.MAX_VALUE, 1, 100);
        ok("极端输入不返回负数", over2 == Long.MAX_VALUE, "v=" + over2);
        ok("projectTotal 溢出保护",
                HlsSpace.projectTotal(Long.MAX_VALUE, 100) == Long.MAX_VALUE, "");
        ok("projectTotal 正常相加",
                HlsSpace.projectTotal(1000, 2000) == 3000, "");

        // ---- 6. 余量向上取整（需求值宁可略多不可略少）----
        ok("余量向上取整", HlsSpace.estimateRemaining(1, 1, 1) == 2, "v=" + HlsSpace.estimateRemaining(1, 1, 1));
        ok("余量常量 = 1.1", HlsSpace.MARGIN_NUM == 11 && HlsSpace.MARGIN_DEN == 10, "");
        ok("采样上限 = 20", HlsSpace.ESTIMATE_SAMPLES == 20, "");

        // ---- 7. build 142 (P4-4): 估算触发条件看「已处理片数」而非「有效样本数」----
        // 长流 1411 片，前 20 片里第 3 片是 0 字节 → 到第 20 片时 sampleCount 只有 19。
        ok("长流有 0 字节分片仍按时触发估算", HlsSpace.estimateDue(20, 1411, 19), "");
        ok("对照：旧判据（样本数够）在此场景会漏估", 19 < HlsSpace.samplesRequired(1411), "");
        ok("处理片数不够时不提前估", !HlsSpace.estimateDue(19, 1411, 19), "");
        ok("最后一片不再估（没有剩余可外推）", !HlsSpace.estimateDue(21, 21, 20), "");
        ok("短流 20 片：第 10 片触发", HlsSpace.estimateDue(10, 20, 9), "");
        ok("短流 20 片：第 9 片不触发", !HlsSpace.estimateDue(9, 20, 9), "");
        ok("前 N 片全 0 字节：无样本不估", !HlsSpace.estimateDue(20, 1411, 0), "");
        ok("单片流永不估", !HlsSpace.estimateDue(1, 1, 1), "");
        long need19 = HlsSpace.estimateRemaining(19L * AVG, 19, 1411 - 20);
        ok("19 个有效样本仍能算出非零 need", need19 > 0, "need=" + need19);

        System.out.println("--------------------------------");
        System.out.println("HlsSpaceTest: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
