import com.tvguo.castlist.RecordBatch;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * build 137 回归基线：按记录 id 批量删除「没有对应文件的历史条目」的纯逻辑。
 *
 * 覆盖：
 *   1) ids 解析：只留纯数字、去重、保序、限量；
 *   2) 路径穿越 / 注入尝试（"../1"、"1;drop"）被丢弃；
 *   3) 可删 / 跳过的划分：有对应文件的记录一律跳过（绝不误删用户的视频文件）。
 *
 * 运行（不依赖 Android SDK）：
 *   javac -encoding UTF-8 -d .temp/tests_batch ^
 *     apk_project/src/com/tvguo/castlist/RecordBatch.java tests/RecordBatchTest.java
 *   java -cp .temp/tests_batch RecordBatchTest
 */
public class RecordBatchTest {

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

    static String j(List<String> l) { return l.toString(); }

    public static void main(String[] args) {
        // ---- 1) ids 解析 ----
        ok("正常解析", j(RecordBatch.parseIds("1,2,3")).equals("[1, 2, 3]"), j(RecordBatch.parseIds("1,2,3")));
        ok("去重且保序", j(RecordBatch.parseIds("3,1,3,2")).equals("[3, 1, 2]"), j(RecordBatch.parseIds("3,1,3,2")));
        ok("丢弃非数字", j(RecordBatch.parseIds("1,abc,2")).equals("[1, 2]"), j(RecordBatch.parseIds("1,abc,2")));
        ok("丢弃路径穿越", j(RecordBatch.parseIds("../1,2")).equals("[2]"), j(RecordBatch.parseIds("../1,2")));
        ok("丢弃注入尝试", j(RecordBatch.parseIds("1;drop,2")).equals("[2]"), j(RecordBatch.parseIds("1;drop,2")));
        ok("空串 → 空", RecordBatch.parseIds("").isEmpty(), "");
        ok("null → 空", RecordBatch.parseIds(null).isEmpty(), "");
        ok("空项被忽略", j(RecordBatch.parseIds("1,,2")).equals("[1, 2]"), j(RecordBatch.parseIds("1,,2")));
        ok("超长数字被丢弃", j(RecordBatch.parseIds("1234567890,5")).equals("[5]"), j(RecordBatch.parseIds("1234567890,5")));
        List<String> many = RecordBatch.parseIds(makeIds(600));
        ok("超过上限被截断到 " + RecordBatch.MAX_IDS, many.size() == RecordBatch.MAX_IDS, "n=" + many.size());
        ok("截断后仍是纯数字", many.get(0).equals("1") && many.get(many.size() - 1).equals("500"),
                many.get(0) + ".." + many.get(many.size() - 1));

        // ---- 2) 可删 / 跳过的划分 ----
        List<String> ids = Arrays.asList("10", "11", "12", "13");
        Set<String> withFile = new HashSet<String>(Arrays.asList("11", "13"));
        ok("有文件的被跳过", j(RecordBatch.skipped(ids, withFile)).equals("[11, 13]"),
                j(RecordBatch.skipped(ids, withFile)));
        ok("其余可删", j(RecordBatch.deletable(ids, withFile)).equals("[10, 12]"),
                j(RecordBatch.deletable(ids, withFile)));
        ok("没有文件时全部可删", RecordBatch.deletable(ids, new HashSet<String>()).size() == 4, "");
        ok("全部有文件时无可删", RecordBatch.deletable(ids, new HashSet<String>(ids)).isEmpty(), "");
        ok("null 集合不炸", RecordBatch.deletable(ids, null).size() == 4, "");
        ok("null 列表不炸", RecordBatch.deletable(null, withFile).isEmpty(), "");

        System.out.println("--------------------------------");
        System.out.println("RecordBatchTest: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    static String makeIds(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= n; i++) { if (i > 1) sb.append(','); sb.append(i); }
        return sb.toString();
    }
}
