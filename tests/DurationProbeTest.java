import com.tvguo.castlist.DurationProbe;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * build 145（v31 复审 P4-2）：DurationProbe 回归单测。
 *
 * 覆盖 v31 复审的 3 个解析器缺陷 + 主路径：
 *   - P3-1：moov 声明长度超过文件实际长度 / 截断 → 不得死循环（每例 3 秒超时守护）；
 *   - P3-2：size==1 的 64 位 largesize box（mdat / moov / mvhd）→ 按 16 字节头解析；
 *   - 主路径：faststart 与尾 moov、mvhd v0 / v1、mvhd 非首个子 box、四舍五入；
 *   - 失败路径：duration=0 / timescale=0 / 全零 / 过短 / moov 前截断 → null。
 *   （P2-1 的 API 26 检查是静态项：编译后 dexdump 不得出现 java/nio/file 引用，见 build 145 验证记录。）
 *
 * 运行（不依赖 Android SDK）：
 *   javac -encoding UTF-8 -d .temp/tests_dur ^
 *     tests/stubs/android/util/Log.java ^
 *     apk_project/src/com/tvguo/castlist/DurationProbe.java ^
 *     tests/DurationProbeTest.java
 *   java -cp .temp/tests_dur DurationProbeTest
 */
public class DurationProbeTest {

    static int pass = 0, fail = 0;
    static File dir;

    static void ok(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
            System.out.println("PASS " + name + (detail.isEmpty() ? "" : " (" + detail + ")"));
        } else {
            fail++;
            System.out.println("FAIL " + name + " " + detail);
        }
    }

    // ---------- 构造 MP4 box ----------

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    /** 普通 box：size(4) + type(4) + body */
    static byte[] box(String type, byte[] body) {
        ByteBuffer b = ByteBuffer.allocate(8 + body.length).order(ByteOrder.BIG_ENDIAN);
        b.putInt(8 + body.length);
        b.put(type.getBytes());
        b.put(body);
        return b.array();
    }

    /** largesize box：size=1(4) + type(4) + largesize(8) + body */
    static byte[] boxLarge(String type, byte[] body) {
        ByteBuffer b = ByteBuffer.allocate(16 + body.length).order(ByteOrder.BIG_ENDIAN);
        b.putInt(1);
        b.put(type.getBytes());
        b.putLong(16L + body.length);
        b.put(body);
        return b.array();
    }

    /** mvhd body：version(1)+flags(3) + creation + modification + timescale + duration + 80 字节余量 */
    static byte[] mvhdBody(int version, int timescale, long duration) {
        ByteBuffer b = ByteBuffer.allocate(version == 1 ? 4 + 16 + 4 + 8 + 80 : 4 + 8 + 4 + 4 + 80)
                .order(ByteOrder.BIG_ENDIAN);
        b.put((byte) version);
        b.put(new byte[3]); // flags
        if (version == 1) {
            b.putLong(0L); b.putLong(0L); // creation / modification
            b.putInt(timescale);
            b.putLong(duration);
        } else {
            b.putInt(0); b.putInt(0);
            b.putInt(timescale);
            b.putInt((int) duration);
        }
        return b.array();
    }

    static byte[] mvhd(int version, int timescale, long duration) {
        return box("mvhd", mvhdBody(version, timescale, duration));
    }

    static byte[] moov(int version, int timescale, long duration) {
        return box("moov", mvhd(version, timescale, duration));
    }

    static byte[] ftyp() {
        return box("ftyp", concat("isom".getBytes(), new byte[]{0, 0, 2, 0},
                "isom".getBytes(), "iso2".getBytes(), "mp41".getBytes()));
    }

    static byte[] mdat(int n) {
        return box("mdat", new byte[n]);
    }

    static File write(String name, byte[] data) throws Exception {
        File f = new File(dir, name);
        FileOutputStream os = new FileOutputStream(f);
        try { os.write(data); } finally { os.close(); }
        return f;
    }

    /** 每例 3 秒超时守护：死循环 → "HANG"（P3-1 的回归断言） */
    static String run(final File f) throws Exception {
        final String[] out = new String[1];
        Thread t = new Thread(new Runnable() {
            public void run() { out[0] = String.valueOf(DurationProbe.parseMp4(f)); }
        });
        t.setDaemon(true);
        t.start();
        t.join(3000);
        if (t.isAlive()) return "HANG";
        return out[0];
    }

    static void expect(String name, File f, String expected) throws Exception {
        String got = run(f);
        ok(name, expected.equals(got), "expected=" + expected + " got=" + got);
    }

    /** build 146（v32 P4-1）：断言结果正确且不慢（修复前 size=4 重复文件约 4 秒/MB）。 */
    static void expectFast(String name, File f, String expected, long maxMs) throws Exception {
        long t0 = System.currentTimeMillis();
        String got = run(f);
        long ms = System.currentTimeMillis() - t0;
        ok(name, expected.equals(got) && !"HANG".equals(got) && ms <= maxMs,
                "expected=" + expected + " got=" + got + " in " + ms + "ms (max " + maxMs + ")");
    }

    /** build 155：HLS media playlist 文本 → 时长字符串（#EXTINF 累加）。 */
    static void hls(String name, String text, String expected) {
        String got;
        try { got = String.valueOf(DurationProbe.parseHlsPlaylist(text)); }
        catch (Exception e) { got = "EX:" + e; }
        ok(name, expected.equals(got), "expected=" + expected + " got=" + got);
    }

    public static void main(String[] args) throws Exception {
        dir = new File(System.getProperty("java.io.tmpdir"),
                "castlist_durprobe_test_" + System.currentTimeMillis());
        dir.mkdirs();

        // ---------- 主路径 ----------
        expect("fast_v0", write("fast_v0.mp4", concat(ftyp(), moov(0, 1000, 125000), mdat(200))), "00:02:05");
        expect("tail_v0", write("tail_v0.mp4", concat(ftyp(), mdat(200), moov(0, 1000, 125000))), "00:02:05");
        expect("fast_v1", write("fast_v1.mp4", concat(ftyp(), moov(1, 1000, 125000), mdat(200))), "00:02:05");
        expect("tail_v1", write("tail_v1.mp4", concat(ftyp(), mdat(200), moov(1, 1000, 125000))), "00:02:05");
        // mvhd 不是 moov 的第一个子 box（前面有 free）
        expect("mvhd_not_first", write("mvhd_not_first.mp4",
                concat(ftyp(), box("moov", concat(box("free", new byte[16]), mvhd(0, 1000, 125000))), mdat(50))),
                "00:02:05");
        // 125.5 s 四舍五入 → 00:02:06
        expect("round_125_5", write("round_125_5.mp4", concat(ftyp(), moov(0, 1000, 125500), mdat(50))), "00:02:06");
        // size==0 的 mdat 延伸到文件末尾（moov 在它前面）
        expect("size0_mdat_after_moov", write("size0_mdat.mp4",
                concat(ftyp(), moov(0, 1000, 125000), new byte[]{0, 0, 0, 0, 'm', 'd', 'a', 't'}, new byte[64])),
                "00:02:05");

        // ---------- 失败路径 ----------
        expect("duration_0", write("duration_0.mp4", concat(ftyp(), moov(0, 1000, 0), mdat(50))), "null");
        expect("timescale_0", write("timescale_0.mp4", concat(ftyp(), moov(0, 0, 125000), mdat(50))), "null");
        expect("allzeros", write("allzeros.mp4", new byte[256]), "null");
        expect("short", write("short.mp4", new byte[]{0, 0, 0, 1}), "null");
        expect("truncated_before_moov", write("trunc_before.mp4",
                concat(ftyp(), new byte[]{0, 0, 0, 50, 'm', 'd', 'a', 't'}, new byte[10])), "null");
        expect("size0_mdat_only", write("size0_mdat_only.mp4",
                concat(ftyp(), new byte[]{0, 0, 0, 0, 'm', 'd', 'a', 't'}, new byte[32])), "null");
        // mdat 声明大小远超文件 → 夹到 EOF，继续往后没有 moov → null
        expect("mdat_huge", write("mdat_huge.mp4",
                concat(ftyp(), new byte[]{0x03, 0, 0, 0, 'm', 'd', 'a', 't'}, new byte[32])), "null");

        // ---------- P3-1：moov 声明范围超过文件实际长度 → 必须快速返回 null，不得死循环 ----------
        expect("p31_moov_beyond_eof", write("garbage.mp4",
                concat(new byte[]{0x03, 0, 0, 0, 'm', 'o', 'o', 'v'}, new byte[40])), "null");
        // moov 声明大小超过文件，但文件里确实有合法 mvhd：夹紧到 EOF 后能读出值也算正常，关键是不卡死
        String over = run(write("moov_over.mp4",
                concat(ftyp(), new byte[]{0, 0, 0x7F, 0, 'm', 'o', 'o', 'v'}, mvhd(0, 1000, 125000))));
        ok("p31_moov_declared_over_file_no_hang", !"HANG".equals(over) && ("null".equals(over) || "00:02:05".equals(over)),
                "got=" + over);
        // 在 moov 中段截断：返回 null 或已读到的时长都行，关键是不卡死
        byte[] full = concat(ftyp(), moov(0, 1000, 125000), mdat(50));
        String trunc = run(write("trunc_mid.mp4", java.util.Arrays.copyOf(full, full.length - 40)));
        ok("p31_truncated_mid_moov_no_hang", !"HANG".equals(trunc), "got=" + trunc);
        // moov 里 mvhd 之前截断（只剩 moov 头 + 几字节）→ null
        expect("p31_moov_cut_before_mvhd", write("moov_cut.mp4",
                concat(ftyp(), new byte[]{0, 0, 1, 0, 'm', 'o', 'o', 'v'}, new byte[8])), "null");

        // ---------- P3-2：size==1 的 64 位 largesize box ----------
        expect("p32_large_mdat_tail", write("large_mdat_tail.mp4",
                concat(ftyp(), boxLarge("mdat", new byte[200]), moov(0, 1000, 125000))), "00:02:05");
        expect("p32_large_moov", write("large_moov.mp4",
                concat(ftyp(), boxLarge("moov", mvhd(0, 1000, 125000)))), "00:02:05");
        expect("p32_large_mvhd", write("large_mvhd.mp4",
                concat(ftyp(), box("moov", boxLarge("mvhd", mvhdBody(0, 1000, 125000))), mdat(50))), "00:02:05");
        expect("p32_large_mdat_v1_tail", write("large_mdat_v1.mp4",
                concat(ftyp(), boxLarge("mdat", new byte[100]), moov(1, 1000, 125000))), "00:02:05");

        // ---------- build 146（v32 P4-1）：非法普通 box size 2..7 不得以 2~7 字节步进慢扫 ----------
        // 旧实现：size=4 重复的 512 KB 文件会扫 ~13 万步、约 2 秒；修复后 size<HEADER 直接夹到 EOF。
        byte[] rep = new byte[512 * 1024];
        for (int i = 0; i < rep.length; i += 4) { rep[i] = 0; rep[i + 1] = 0; rep[i + 2] = 0; rep[i + 3] = 4; }
        expectFast("p41_size4_repeat_512k", write("size4_repeat.mp4", rep), "null", 300);
        byte[] rep7 = new byte[7 * 32768];
        for (int i = 0; i < rep7.length; i += 7) { rep7[i] = 0; rep7[i + 1] = 0; rep7[i + 2] = 0; rep7[i + 3] = 7; }
        expectFast("p41_size7_repeat_224k", write("size7_repeat.mp4", rep7), "null", 300);
        // 单个 size=2 / size=7 头 + 后面有完整 ftyp+moov：非法 size 夹到 EOF，不再扫描后面 → null
        expectFast("p41_size2_then_moov", write("size2_then_moov.mp4",
                concat(new byte[]{0, 0, 0, 2, 'f', 'r', 'e', 'e'}, ftyp(), moov(0, 1000, 125000))), "null", 300);
        expectFast("p41_size7_then_moov", write("size7_then_moov.mp4",
                concat(new byte[]{0, 0, 0, 7, 'f', 'r', 'e', 'e'}, ftyp(), moov(0, 1000, 125000))), "null", 300);

        // ---------- build 155：HLS 时长（media playlist 的 #EXTINF 累加）----------
        hls("hls_basic", "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:9.009,\nseg0.ts\n"
                + "#EXTINF:9.009,\nseg1.ts\n#EXTINF:9.009,\nseg2.ts\n#EXT-X-ENDLIST\n", "00:00:27");
        // 逗号后的标题 / 无逗号 / CRLF / 行首尾空白都要能容错；10+5.5+12=27.5s 四舍五入 → 28
        hls("hls_titles_crlf_round", "#EXTM3U\r\n  #EXTINF:10,标题一  \r\nseg0.ts\r\n"
                + "#EXTINF:5.5,    \r\nseg1.ts\r\n#EXTINF:12\r\nseg2.ts\r\n", "00:00:28");
        // 超过 1 小时 / 超过 1 天的进位
        hls("hls_hours", "#EXTINF:7325.4,\nseg0.ts\n", "02:02:05");
        hls("hls_over_day", "#EXTINF:90061,\nseg0.ts\n", "25:01:01");
        // 非法单行只跳过该行，不影响其他行（非数字 / 空 / 非正 / NaN / Infinity）
        hls("hls_skip_bad_lines", "#EXTINF:abc,\n#EXTINF:,\n#EXTINF:0,\n#EXTINF:-5,\n"
                + "#EXTINF:NaN,\n#EXTINF:Infinity,\n#EXTINF:10,\nseg.ts\n", "00:00:10");
        // 失败路径：无 #EXTINF / 空文本 / null / 全非法 / 累加太短舍成 0 / 超大数溢出
        hls("hls_no_extinf", "#EXTM3U\n#EXT-X-TARGETDURATION:10\nseg0.ts\n", "null");
        hls("hls_targetduration_not_counted", "#EXTM3U\n#EXT-X-TARGETDURATION:3600\n#EXT-X-ENDLIST\n", "null");
        hls("hls_empty", "", "null");
        hls("hls_null", null, "null");
        hls("hls_all_invalid", "#EXTINF:abc,\n#EXTINF:-1,\n#EXTINF:0,\n", "null");
        hls("hls_sum_round_to_zero", "#EXTINF:0.4,\nseg.ts\n", "null");
        hls("hls_huge_overflow", "#EXTINF:1e20,\nseg.ts\n", "null");
        // 小写前缀不算 #EXTINF（HLS 规范为大写），不属于媒体 playlist 的文本拿不到时长
        hls("hls_lowercase_ignored", "#extinf:10,\nseg.ts\n", "null");

        System.out.println("---");
        System.out.println("passed=" + pass + " failed=" + fail);
        if (fail > 0) System.exit(1);
    }
}
