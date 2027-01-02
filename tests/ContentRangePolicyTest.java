import com.tvguo.castlist.ContentRangePolicy;

/**
 * build 167（v38 批次 B / P1-02）：Content-Range 总长 `*` 与 getLen/lenUnknown 判定矩阵。
 * 对应报告场景：
 *   V03 本地 32 KiB + 206 `bytes 32768-65535/*` → 总长未知、不写 getLen、不得清 lenUnknown（保持 partial）
 *   V06 每段 32 KiB 带完整数字总长 → 不得满足 getLen 捷径被提前判满，必须按 crTotal 补齐
 *   200 全量 + Content-Length 未知 HEAD → getLen 规则保留（可清 lenUnknown）
 *   206 进度分母不得拿区间长度（base+need）冒充总长
 */
public class ContentRangePolicyTest {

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

    public static void main(String[] args) {
        // ---- totalUnknown ----
        ok("V03 206 且 crTotal=-1（*）→ 总长未知", ContentRangePolicy.totalUnknown(true, -1));
        ok("206 且 crTotal=0（缺失）→ 总长未知", ContentRangePolicy.totalUnknown(true, 0));
        ok("V06 206 且 crTotal=262144 → 总长已知", !ContentRangePolicy.totalUnknown(true, 262144));
        ok("200 全量（非 206）crTotal=-1 → 不是「206 总长未知」", !ContentRangePolicy.totalUnknown(false, -1));

        // ---- shouldWriteGetLen：仅 200 全量 base==0 且 CL>0 ----
        ok("V03 206 CL=32768 → 不写 getLen", !ContentRangePolicy.shouldWriteGetLen(true, 32768, 32768));
        ok("V06 206 CL=32768 → 不写 getLen", !ContentRangePolicy.shouldWriteGetLen(true, 65536, 32768));
        ok("200 全量 base=0 CL=262144 → 写 getLen", ContentRangePolicy.shouldWriteGetLen(false, 0, 262144));
        ok("200 全量 base>0（异常）→ 不写 getLen", !ContentRangePolicy.shouldWriteGetLen(false, 32768, 32768));
        ok("200 全量无 CL（-1）→ 不写 getLen", !ContentRangePolicy.shouldWriteGetLen(false, 0, -1));

        // ---- canClearLenUnknownByGetLen ----
        ok("V03 关键反例：crTotalUnknown 时即使 getLen==total 也不得清 lenUnknown",
                !ContentRangePolicy.canClearLenUnknownByGetLen(true, false, 65536, 65536, -1));
        ok("V03 若误标 is206 也绝不清", !ContentRangePolicy.canClearLenUnknownByGetLen(false, true, 65536, 65536, -1));
        ok("V03 有 crTotal>0 时不能走 getLen 捷径", !ContentRangePolicy.canClearLenUnknownByGetLen(false, false, 65536, 65536, 65536));
        ok("200 全量 + getLen>0 + total>=getLen → 清 lenUnknown（旧规则保留）",
                ContentRangePolicy.canClearLenUnknownByGetLen(false, false, 65536, 65536, -1));
        ok("200 全量 + total<getLen（短读）→ 不清",
                !ContentRangePolicy.canClearLenUnknownByGetLen(false, false, 65536, 32768, -1));
        ok("200 全量无 getLen → 不清", !ContentRangePolicy.canClearLenUnknownByGetLen(false, false, -1, 65536, -1));

        // ---- fillByCrTotal ----
        ok("V03 总长未知 → 不进补齐循环", !ContentRangePolicy.fillByCrTotal(true, -1));
        ok("V06 crTotal=262144 且未标未知 → 进补齐循环", ContentRangePolicy.fillByCrTotal(false, 262144));
        ok("crTotal=-1 且未标未知 → 不进补齐循环", !ContentRangePolicy.fillByCrTotal(false, -1));

        // ---- progressDenominator ----
        ok("206 数字总长优先", ContentRangePolicy.progressDenominator(true, 262144, 32768, 65536, 0) == 262144);
        ok("V03 206 总长 `*` 不得用 base+CL 冒充（无历史 total → 0）",
                ContentRangePolicy.progressDenominator(true, -1, 32768, 32768, 0) == 0);
        ok("206 总长 `*` 有历史 total 时保留历史值",
                ContentRangePolicy.progressDenominator(true, -1, 32768, 32768, 262144) == 262144);
        ok("200 全量用 base+CL（base=0）", ContentRangePolicy.progressDenominator(false, -1, 262144, 0, 0) == 262144);
        ok("200 全量无 CL 用既有 total", ContentRangePolicy.progressDenominator(false, -1, -1, 0, 999) == 999);
        ok("200 全量无 CL 无历史 → 0", ContentRangePolicy.progressDenominator(false, -1, -1, 0, 0) == 0);

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
