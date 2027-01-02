import com.tvguo.castlist.EntityTrust;

/**
 * build 167（v38 批次 B / P1-01）：可信实体依据判定纯逻辑回归。
 * 覆盖：强/弱 ETag、Last-Modified 三种 HTTP-date 严格解析、classify/kindOf/usable/ifRange/pick/responseMatches。
 * 运行：javac -encoding UTF-8 -d .temp/tests_b167 apk_project/src/com/tvguo/castlist/EntityTrust.java tests/EntityTrustTest.java
 */
public class EntityTrustTest {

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
        // ---- 强 / 弱 ETag ----
        ok("强 ETag \"abc\" 可信", EntityTrust.isStrongEtag("\"abc\""));
        ok("强 ETag \"\"（空引号）可信", EntityTrust.isStrongEtag("\"\""));
        ok("强 ETag 带空格 trim 后可信", EntityTrust.isStrongEtag("  \"abc\"  "));
        ok("弱 ETag W/\"abc\" 非强", !EntityTrust.isStrongEtag("W/\"abc\""));
        ok("弱 ETag 小写 w/ 非强", !EntityTrust.isStrongEtag("w/\"abc\""));
        ok("无引号串 abc 非强", !EntityTrust.isStrongEtag("abc"));
        ok("单引号非强", !EntityTrust.isStrongEtag("'abc'"));
        ok("null 非强", !EntityTrust.isStrongEtag(null));
        ok("空串非强", !EntityTrust.isStrongEtag(""));
        ok("弱 ETag W/\"abc\" 识别为弱", EntityTrust.isWeakEtag("W/\"abc\""));
        ok("弱 ETag 小写 w/ 识别为弱", EntityTrust.isWeakEtag("w/\"abc\""));
        ok("强 ETag 不是弱", !EntityTrust.isWeakEtag("\"abc\""));

        // ---- Last-Modified 三种 HTTP-date ----
        String imf = "Sun, 06 Nov 1994 08:49:37 GMT";
        String rfc850 = "Sunday, 06-Nov-94 08:49:37 GMT";
        String asctime = "Sun Nov  6 08:49:37 1994";
        ok("IMF-fixdate 合法", EntityTrust.isLastModified(imf));
        ok("RFC 850 合法", EntityTrust.isLastModified(rfc850));
        ok("asctime 合法", EntityTrust.isLastModified(asctime));
        ok("Last-Modified 空串非法", !EntityTrust.isLastModified(""));
        ok("Last-Modified 任意串非法", !EntityTrust.isLastModified("not-a-date"));
        ok("Last-Modified 带尾缀垃圾非法（严格全串解析）", !EntityTrust.isLastModified(imf + "garbage"));
        ok("Last-Modified 非法日期（2 月 30 日）非法", !EntityTrust.isLastModified("Sun, 30 Feb 1994 08:49:37 GMT"));
        ok("Last-Modified 非法月名非法", !EntityTrust.isLastModified("Sun, 06 Foo 1994 08:49:37 GMT"));

        // ---- classify / isTrusted / kindOf ----
        ok("classify 强 ETag → etag", EntityTrust.KIND_ETAG.equals(EntityTrust.classify("\"v1\"")));
        ok("classify LM → lm", EntityTrust.KIND_LM.equals(EntityTrust.classify(imf)));
        ok("classify 弱 ETag → 空", EntityTrust.classify("W/\"v1\"").isEmpty());
        ok("classify 未知串 → 空", EntityTrust.classify("xyz").isEmpty());
        ok("classify null → 空", EntityTrust.classify(null).isEmpty());
        ok("isTrusted 强 ETag", EntityTrust.isTrusted("\"v1\""));
        ok("isTrusted LM", EntityTrust.isTrusted(imf));
        ok("isTrusted 弱 ETag false", !EntityTrust.isTrusted("W/\"v1\""));
        ok("kindOf 缺 k 按值推断强 ETag", EntityTrust.KIND_ETAG.equals(EntityTrust.kindOf("\"v1\"", "")));
        ok("kindOf 缺 k 按值推断 LM", EntityTrust.KIND_LM.equals(EntityTrust.kindOf(imf, null)));
        ok("kindOf k 与值一致 → 该类型", EntityTrust.KIND_ETAG.equals(EntityTrust.kindOf("\"v1\"", "etag")));
        ok("kindOf k 与值矛盾（k=etag 但值是 LM）→ 空", EntityTrust.kindOf(imf, "etag").isEmpty());
        ok("kindOf 弱 ETag 即使 k=etag → 空", EntityTrust.kindOf("W/\"v1\"", "etag").isEmpty());

        // ---- usable / ifRange ----
        ok("usable 强 ETag + len=0 → 可续传", EntityTrust.usable("\"v1\"", "etag", 0));
        ok("usable 强 ETag + len>0 → 可续传", EntityTrust.usable("\"v1\"", "", 12345));
        ok("usable LM + len>0 → 可续传", EntityTrust.usable(imf, "lm", 12345));
        ok("usable LM + len=0 → 不可续传（缺总长）", !EntityTrust.usable(imf, "lm", 0));
        ok("usable LM + len=-1 → 不可续传", !EntityTrust.usable(imf, "lm", -1));
        ok("usable 弱 ETag → 不可续传", !EntityTrust.usable("W/\"v1\"", "etag", 12345));
        ok("usable 空串 → 不可续传", !EntityTrust.usable("", "", 12345));
        ok("usable 只有 len（V04）→ 不可续传", !EntityTrust.usable("", "etag", 12345));
        ok("ifRange 可信返回原值", "\"v1\"".equals(EntityTrust.ifRange("\"v1\"", "etag", 0)));
        ok("ifRange 不可信返回空串", EntityTrust.ifRange("W/\"v1\"", "etag", 0).isEmpty());

        // ---- pick：强 ETag 优先，其次 LM；弱 ETag 忽略 ----
        String[] p1 = EntityTrust.pick("\"e1\"", imf);
        ok("pick 强 ETag 优先", "\"e1\"".equals(p1[0]) && EntityTrust.KIND_ETAG.equals(p1[1]));
        String[] p2 = EntityTrust.pick("W/\"weak\"", imf);
        ok("pick 弱 ETag 忽略 → 取 LM", imf.equals(p2[0]) && EntityTrust.KIND_LM.equals(p2[1]));
        String[] p3 = EntityTrust.pick("W/\"weak\"", "bad-date");
        ok("pick 弱 ETag + 非法 LM → 空", p3[0].isEmpty() && p3[1].isEmpty());
        String[] p4 = EntityTrust.pick(null, null);
        ok("pick 全空 → 空", p4[0].isEmpty() && p4[1].isEmpty());

        // ---- responseMatches ----
        ok("responseMatches 强 ETag 一致", EntityTrust.responseMatches("\"e1\"", "etag", "\"e1\"", null));
        ok("responseMatches 强 ETag 不一致", !EntityTrust.responseMatches("\"e1\"", "etag", "\"e2\"", null));
        ok("responseMatches 强 ETag 响应缺失校验器 → false（V02/不采信）",
                !EntityTrust.responseMatches("\"e1\"", "etag", null, null));
        ok("responseMatches 强 ETag 响应只有弱 ETag → false",
                !EntityTrust.responseMatches("\"e1\"", "etag", "W/\"e1\"", null));
        ok("responseMatches LM 一致", EntityTrust.responseMatches(imf, "lm", null, imf));
        ok("responseMatches LM 不一致", !EntityTrust.responseMatches(imf, "lm", null, rfc850));
        ok("responseMatches 无依据 → false", !EntityTrust.responseMatches("", "", "\"e1\"", imf));
        ok("responseMatches 旧记录缺 k 按值推断", EntityTrust.responseMatches("\"e1\"", "", "\"e1\"", null));

        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
