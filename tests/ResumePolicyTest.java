import com.tvguo.castlist.ResumePolicy;

/**
 * build 167（v38 批次 B / P1-01）：断点续传决策矩阵（入口 / 已下满捷径 / 206 强校验）。
 * 对应报告场景：
 *   V01 无 .rmeta 旧断点 → entryUsable=false（整份取新，不盲续传）
 *   V04 只有 len 无校验器 → entryUsable=false
 *   V02 已下满：前缀相同但无可信依据 / 校验器未回显 → shortcutAllowed=false
 *   V05/V07 持有旧校验器、源站回新版 → 206 校验器回显不一致 → accept206=false（整份重下）
 *   R04 同任务无校验器（未带 If-Range）→ accept206=true（按 Content-Range 逐轮补齐）
 */
public class ResumePolicyTest {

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
        String etag = "\"e1\"";
        String lm = "Sun, 06 Nov 1994 08:49:37 GMT";

        // ---- 入口决策矩阵 ----
        ok("V01 无 .rmeta（rmExists=false）→ 丢弃整份重下",
                !ResumePolicy.entryUsable(false, "", "", 0, 0));
        ok("V01 无 .rmeta 但 HEAD 已知长度 → 丢弃",
                !ResumePolicy.entryUsable(false, "", "", 0, 262144));
        ok("V04 只有 len 无校验器 → 丢弃", !ResumePolicy.entryUsable(true, "", "", 32768, 0));
        ok("V04 空 v + k=l etag 矛盾 → 丢弃", !ResumePolicy.entryUsable(true, "", "etag", 32768, 262144));
        ok("弱 ETag 断点 → 不可续传", !ResumePolicy.entryUsable(true, "W/\"e1\"", "etag", 32768, 262144));
        ok("强 ETag + len=0（总长未知）→ 可续传",
                ResumePolicy.entryUsable(true, etag, "etag", 0, 0));
        ok("强 ETag + len 与 HEAD 一致 → 可续传",
                ResumePolicy.entryUsable(true, etag, "etag", 262144, 262144));
        ok("强 ETag + 长度变化 → 丢弃",
                !ResumePolicy.entryUsable(true, etag, "etag", 262144, 524288));
        ok("LM + len>0 → 可续传", ResumePolicy.entryUsable(true, lm, "lm", 262144, 262144));
        ok("LM + len=0 → 丢弃（次优依据需已知总长）", !ResumePolicy.entryUsable(true, lm, "lm", 0, 0));
        ok("LM + 长度变化 → 丢弃", !ResumePolicy.entryUsable(true, lm, "lm", 262144, 300000));
        ok("旧 .rmeta 缺 k 强 ETag 按值推断 → 可续传",
                ResumePolicy.entryUsable(true, etag, "", 0, 262144));
        ok("boundKind 可用 → etag", "etag".equals(ResumePolicy.boundKind(true, etag, "etag")));
        ok("boundKind 不可用 → 空", ResumePolicy.boundKind(false, etag, "etag").isEmpty());

        // ---- 已下满捷径 ----
        ok("V02 前缀相同但无可信依据 → 拒绝捷径",
                !ResumePolicy.shortcutAllowed(false, true, true, 0, 262144, true, 262144));
        ok("V02 可信依据 + 前缀相同但 206 未回显校验器 → 拒绝",
                !ResumePolicy.shortcutAllowed(true, true, false, 0, 262144, true, 262144));
        ok("可信依据 + 回显一致 + 前缀一致 + 起点0 + 数字总长相等 → 放行",
                ResumePolicy.shortcutAllowed(true, true, true, 0, 262144, true, 262144));
        ok("非 206（200 整包）→ 拒绝", !ResumePolicy.shortcutAllowed(true, false, true, 0, 262144, true, 262144));
        ok("起点不是 0 → 拒绝", !ResumePolicy.shortcutAllowed(true, true, true, 1024, 262144, true, 262144));
        ok("Content-Range 总长 `*`（-1）→ 拒绝",
                !ResumePolicy.shortcutAllowed(true, true, true, 0, -1, true, 262144));
        ok("数字总长与 remoteLen 不等 → 拒绝",
                !ResumePolicy.shortcutAllowed(true, true, true, 0, 100, true, 262144));
        ok("前缀不一致 → 拒绝", !ResumePolicy.shortcutAllowed(true, true, true, 0, 262144, false, 262144));

        // ---- 206 响应强校验 ----
        ok("R04 同任务未带 If-Range → 接受 206（逐轮补齐）", ResumePolicy.accept206(false, false, 262144, 0));
        ok("R04 同任务未带 If-Range 且总长未知 → 接受（交由上层）", ResumePolicy.accept206(false, false, -1, 0));
        ok("V05/V07 带 If-Range 但校验器不一致 → 拒绝（整份重下）",
                !ResumePolicy.accept206(true, false, 262144, 262144));
        ok("带 If-Range 且响应缺校验器 → 拒绝", !ResumePolicy.accept206(true, false, 262144, 0));
        ok("带 If-Range 校验器一致 + 数字总长与 .rmeta 相等 → 接受",
                ResumePolicy.accept206(true, true, 262144, 262144));
        ok("带 If-Range 校验器一致 + 数字总长与 .rmeta 不等 → 拒绝",
                !ResumePolicy.accept206(true, true, 300000, 262144));
        ok("带 If-Range 校验器一致 + 总长 `*`（未知，无法对比）→ 接受",
                ResumePolicy.accept206(true, true, -1, 262144));
        ok("带 If-Range 校验器一致 + rmeta 无总长 → 接受（仅 ETag 依据）",
                ResumePolicy.accept206(true, true, 262144, 0));

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
