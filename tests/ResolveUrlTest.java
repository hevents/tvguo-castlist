import java.net.MalformedURLException;
import java.net.URL;

/**
 * resolveUrl 回归基线（与 WebServer.resolveUrl 同实现）。
 * 覆盖：绝对 / 根相对 / 同目录 / 子目录 / 父级 ../ / query 保留 / ./ / https / 带端口 / root-only。
 * 运行：javac -encoding UTF-8 tests/ResolveUrlTest.java && java -cp . ResolveUrlTest
 * 注意：../ 与 ./ 已由 new URL(new URL(base), ref) 规范化（见 WebServer.resolveUrl）。
 */
public class ResolveUrlTest {

    // 与 WebServer.resolveUrl 完全一致的实现（private static 副本）
    static String resolveUrl(String base, String ref) throws MalformedURLException {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref;
        try {
            return new URL(new URL(base), ref).toString();
        } catch (Exception e) {
            URL b = new URL(base);
            if (ref.startsWith("/")) return b.getProtocol() + "://" + b.getHost()
                    + (b.getPort() > 0 ? ":" + b.getPort() : "") + ref;
            String path = b.getPath();
            int slash = path.lastIndexOf('/');
            String dir = (slash >= 0 ? path.substring(0, slash + 1) : "/");
            return b.getProtocol() + "://" + b.getHost()
                    + (b.getPort() > 0 ? ":" + b.getPort() : "") + dir + ref;
        }
    }

    static int pass = 0, fail = 0;
    static void eq(String name, String got, String want) {
        if (got.equals(want)) { pass++; System.out.println("PASS " + name); }
        else { fail++; System.out.println("FAIL " + name + " got=" + got + " want=" + want); }
    }

    public static void main(String[] a) throws MalformedURLException {
        String base = "http://cdn.example.com/vod/seg/playlist.m3u8";
        eq("absolute", resolveUrl(base, "http://other.com/a.ts"), "http://other.com/a.ts");
        eq("root-relative", resolveUrl(base, "/media/b.ts"), "http://cdn.example.com/media/b.ts");
        eq("relative-same-dir", resolveUrl(base, "seg-1.ts"), "http://cdn.example.com/vod/seg/seg-1.ts");
        eq("relative-subdir", resolveUrl(base, "sub/seg-2.ts"), "http://cdn.example.com/vod/seg/sub/seg-2.ts");
        eq("parent-dotdot", resolveUrl(base, "../other/seg-3.ts"), "http://cdn.example.com/vod/other/seg-3.ts");
        eq("query-preserved", resolveUrl(base, "seg-4.ts?x=1"), "http://cdn.example.com/vod/seg/seg-4.ts?x=1");
        eq("dot-slash", resolveUrl(base, "./seg-5.ts"), "http://cdn.example.com/vod/seg/seg-5.ts");
        eq("https-base", resolveUrl("https://h.com/a/b.m3u8", "c.ts"), "https://h.com/a/c.ts");
        eq("port-base", resolveUrl("http://h.com:8080/a/b.m3u8", "c.ts"), "http://h.com:8080/a/c.ts");
        eq("root-only", resolveUrl("http://h.com/play.m3u8", "x.ts"), "http://h.com/x.ts");

        System.out.println("\n" + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}