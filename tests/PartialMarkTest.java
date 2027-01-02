import com.tvguo.castlist.PartialMark;

/**
 * build 157 回归（v37 评审 P1-07）：完整性未验证旁路标记的命名规则。
 *
 * 运行（不依赖 Android SDK）：
 *   javac -encoding UTF-8 -d .temp/tests_partial ^
 *     apk_project/src/com/tvguo/castlist/PartialMark.java tests/PartialMarkTest.java
 *   java -cp .temp/tests_partial PartialMarkTest
 */
public class PartialMarkTest {

    static int pass = 0, fail = 0;

    static void ok(String name, boolean cond, String detail) {
        if (cond) { pass++; System.out.println("PASS " + name + (detail.isEmpty() ? "" : " (" + detail + ")")); }
        else { fail++; System.out.println("FAIL " + name + " " + detail); }
    }

    public static void main(String[] args) {
        // 1) 成品名 → 标记名
        ok("marker_basic", "movie.mp4.partial".equals(PartialMark.markerName("movie.mp4")), PartialMark.markerName("movie.mp4"));
        ok("marker_cn", "标题 (2).mp4.partial".equals(PartialMark.markerName("标题 (2).mp4")), PartialMark.markerName("标题 (2).mp4"));
        ok("marker_empty", "".equals(PartialMark.markerName("")), "");
        ok("marker_null", "".equals(PartialMark.markerName(null)), "");

        // 2) 标记识别：有主名的 .partial 才算
        ok("is_marker_true", PartialMark.isMarker("movie.mp4.partial"), "");
        ok("is_marker_bare_suffix", !PartialMark.isMarker(".partial"), "纯 .partial 不算");
        ok("is_marker_empty", !PartialMark.isMarker(""), "");
        ok("is_marker_null", !PartialMark.isMarker(null), "");
        ok("is_marker_normal_mp4", !PartialMark.isMarker("movie.mp4"), "");
        ok("is_marker_partial_word", !PartialMark.isMarker("movie.partial.mp4"), "中间出现不算");
        ok("is_marker_part_file", !PartialMark.isMarker("movie.mp4.part.7"), "半成品不是标记");

        // 3) 标记名 → 成品名（与 markerName 互逆）
        ok("name_of_basic", "movie.mp4".equals(PartialMark.fileNameOf("movie.mp4.partial")), PartialMark.fileNameOf("movie.mp4.partial"));
        ok("name_of_cn", "标题 (2).mp4".equals(PartialMark.fileNameOf("标题 (2).mp4.partial")), PartialMark.fileNameOf("标题 (2).mp4.partial"));
        ok("name_of_not_marker", "".equals(PartialMark.fileNameOf("movie.mp4")), "");
        ok("name_of_bare", "".equals(PartialMark.fileNameOf(".partial")), "");

        // 4) 互逆往返
        String[] names = {"movie.mp4", "标题.mp4", "a b (3).mp4", "x.y.z.mp4"};
        boolean roundTrip = true;
        for (int i = 0; i < names.length; i++) {
            String m = PartialMark.markerName(names[i]);
            if (!PartialMark.isMarker(m) || !names[i].equals(PartialMark.fileNameOf(m))) roundTrip = false;
        }
        ok("roundtrip", roundTrip, "");

        // 5) 与既有临时文件规则不冲突：标记不是 .part.<数字> 形态的残片
        ok("marker_not_stale_part_suffix", PartialMark.isMarker("movie.mp4.partial")
                && !"movie.mp4.partial".matches(".*\\.part\\.\\d+(\\.restart)?$"), "");

        // 6) build 169（v38 P1-07）：兜底第二旁路标记 .partial2
        ok("marker2_basic", "movie.mp4.partial2".equals(PartialMark.markerName2("movie.mp4")), PartialMark.markerName2("movie.mp4"));
        ok("marker2_cn", "标题 (2).mp4.partial2".equals(PartialMark.markerName2("标题 (2).mp4")), PartialMark.markerName2("标题 (2).mp4"));
        ok("marker2_empty", "".equals(PartialMark.markerName2("")), "");
        ok("marker2_null", "".equals(PartialMark.markerName2(null)), "");
        ok("is_marker2_true", PartialMark.isMarker2("movie.mp4.partial2"), "");
        ok("is_marker2_bare", !PartialMark.isMarker2(".partial2"), "纯 .partial2 不算");
        ok("is_marker2_null", !PartialMark.isMarker2(null), "");
        ok("is_marker2_normal", !PartialMark.isMarker2("movie.mp4"), "");
        ok("is_marker2_partial_word", !PartialMark.isMarker2("movie.partial2.mp4"), "中间出现不算");
        ok("is_marker_both_primary", PartialMark.isMarker("movie.mp4.partial"), "");
        ok("is_marker_both_backup", PartialMark.isMarker("movie.mp4.partial2"), "isMarker 同时认备标记");
        ok("is_marker_not_partialx", !PartialMark.isMarker("movie.mp4.partialx"), "");
        ok("name_of_backup", "movie.mp4".equals(PartialMark.fileNameOf("movie.mp4.partial2")), PartialMark.fileNameOf("movie.mp4.partial2"));
        ok("name_of2_basic", "movie.mp4".equals(PartialMark.fileNameOf2("movie.mp4.partial2")), PartialMark.fileNameOf2("movie.mp4.partial2"));
        ok("name_of2_primary_is_empty", "".equals(PartialMark.fileNameOf2("movie.mp4.partial")), "");
        ok("name_of2_not_marker", "".equals(PartialMark.fileNameOf2("movie.mp4")), "");
        boolean roundTrip2 = true;
        for (int i = 0; i < names.length; i++) {
            String m = PartialMark.markerName2(names[i]);
            if (!PartialMark.isMarker2(m) || !PartialMark.isMarker(m)
                    || !names[i].equals(PartialMark.fileNameOf2(m))
                    || !names[i].equals(PartialMark.fileNameOf(m))) roundTrip2 = false;
        }
        ok("roundtrip2", roundTrip2, "");

        System.out.println("---- " + (fail == 0 ? "ALL PASS" : "FAILED") + " pass=" + pass + " fail=" + fail + " ----");
        if (fail > 0) System.exit(1);
    }
}
