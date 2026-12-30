package com.tvguo.castlist;

import android.util.Log;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/**
 * build 144: 从下载完成的 mp4 文件容器里读取时长（moov/mvhd box）。
 * <p>
 * 纯容器解析、不依赖电视端报时：下载完成后作为兜底补全缺失时长，
 * 适用于一般（非 HLS）下载流程；解析失败返回 null，调用方保持原时长不变。
 * <p>
 * 实现要点：mp4 由顶层 box 链组成（ftyp / moov / mdat …）。逐 box 扫描，
 * 遇到 mdat 按其长度直接跳过（几十 MB 的大文件只 seek 不读），找到 moov
 * 后在其范围内定位 mvhd，读出 timescale 与 duration 换算秒数。兼容 moov
 * 在文件头（fast start）与文件末尾两种布局，以及 mvhd v0（4 字节时长）
 * 与 v1（8 字节时长）两种版本。
 * <p>
 * build 155：新增 {@link #parseHlsPlaylist}——HLS 下载拼出来的是 MPEG-TS 拼接文件（不是 mp4 容器），
 * {@link #parseMp4} 读不出；改为在下载时从 media playlist 文本累加 {@code #EXTINF} 取总时长。
 * <p>
 * build 145（v31 复审整改）：
 * <ul>
 *   <li>P2-1：改用 {@code FileInputStream.getChannel()}（API 1）打开文件，不再用 API 26 的
 *       {@code java.nio.file}（{@code File.toPath()} / {@code FileChannel.open(Path,…)}），
 *       minSdk=21 的 Android 5.0~7.1 上不会再抛 Error 把下载线程打死；</li>
 *   <li>P3-1：{@link #boxEnd} 夹紧到文件长度、循环保证每次前进、{@link #readExact} 校验读满，
 *       {@code moov} 声明长度超过文件实际长度（截断/恶意文件）时不再死循环；</li>
 *   <li>P3-2：{@code size==1} 的 64 位 largesize box 按 16 字节头处理
 *       （largesize 从 {@code pos+8} 读），子 box 的起始位置同样按 headerLen 计算。</li>
 * </ul>
 * build 146（v32 P4-1）：{@link #boxEnd} 普通分支补下界 {@code size < HEADER} → 夹到 EOF，
 * 非法 size 2..7 不再以 2~7 字节步进慢扫畸形文件（修复前约 4 秒/MB）。
 */
public final class DurationProbe {
    private static final String TAG = "CastList";
    private static final int U32 = 4;
    /** 普通 box 头：size(4) + type(4) */
    private static final long HEADER = 8L;
    /** largesize box 头：size(4) + type(4) + largesize(8) */
    private static final long HEADER_LARGE = 16L;

    private DurationProbe() {}

    /** 解析 mp4 时长，返回 "HH:MM:SS"；无法解析返回 null。 */
    public static String parseMp4(File file) {
        if (file == null || !file.isFile() || file.length() < HEADER + U32) return null;
        FileChannel ch = null;
        try {
            // build 145 (v31 P2-1): FileInputStream.getChannel() 与 FileChannel.read/size 都是 API 1；
            // 原 FileChannel.open(file.toPath()) 是 API 26，minSdk=21 的机器上会抛 Error。
            ch = new FileInputStream(file).getChannel();
            long pos = 0;
            long size = ch.size();
            while (pos + HEADER <= size) {
                long boxSize = u32(ch, pos);
                String type = type(ch, pos + U32);
                long headerLen = (boxSize == 1) ? HEADER_LARGE : HEADER;
                long boxEnd = boxEnd(ch, pos, boxSize);
                if ("moov".equals(type)) {
                    // moov 内容从 pos+headerLen 开始（largesize 时是 16 字节头）
                    return findMvhd(ch, pos + headerLen, boxEnd);
                }
                if (boxEnd <= pos) break; // 防御：boxEnd 已保证 >= pos+HEADER，正常不可达
                pos = boxEnd; // 跳过 mdat / 其他 box，继续往后找
            }
        } catch (Exception e) {
            Log.w(TAG, "DurationProbe skip: " + e.getMessage());
        } finally {
            if (ch != null) try { ch.close(); } catch (IOException ignored) {}
        }
        return null;
    }

    /**
     * box 结束位置（永远夹紧在 [pos+HEADER, 文件长度] 内，绝不越过 EOF）。
     * size==0 表示延伸到文件末尾；size==1 时紧跟 type 的 8 字节是 largesize（从 pos+8 读）。
     */
    private static long boxEnd(FileChannel ch, long pos, long size) throws IOException {
        long fileSize = ch.size();
        if (size == 0) return fileSize;
        if (size == 1) {
            long large = u64(ch, pos + HEADER); // largesize 在 pos+8，不是 pos+4
            if (large < HEADER_LARGE || large > fileSize - pos) return fileSize; // 非法/越界 → 夹到 EOF
            return pos + large;
        }
        // build 146（v32 P4-1）：ISO BMFF 合法普通 size 只有 >=HEADER（0/1 已在上方处理）；
        // 2..7 属非法长度，若不拦会以 2~7 字节步进扫描畸形文件（每 MB 约 4 秒），
        // 与「永远夹紧在 [pos+HEADER, 文件长度]」的注释不符。夹到 EOF 终止。
        if (size < HEADER) return fileSize;
        if (size > fileSize - pos) return fileSize; // 声明长度超过文件实际长度 → 夹到 EOF
        return pos + size;
    }

    /** 在 [start, end) 范围内顺序找 mvhd（moov 的直接子 box）。 */
    private static String findMvhd(FileChannel ch, long start, long end) throws IOException {
        long limit = Math.min(end, ch.size());
        long pos = start;
        while (pos + HEADER <= limit) {
            long boxSize = u32(ch, pos);
            String type = type(ch, pos + U32);
            long headerLen = (boxSize == 1) ? HEADER_LARGE : HEADER;
            long rawEnd = boxEnd(ch, pos, boxSize);
            if ("mvhd".equals(type)) {
                return readMvhd(ch, pos + headerLen, Math.min(rawEnd, limit));
            }
            long next = Math.min(rawEnd, limit);
            if (next <= pos) break; // 保证前进，防死循环
            pos = next;
        }
        return null;
    }

    /**
     * 读取 mvhd 内容（pos 指向 version 字段，end 是该 box 的结束位置）。
     * mvhd 布局：version(1)+flags(3) + creation_time + modification_time + timescale(4) + duration
     * v0: creation/modification 各 4 字节，duration 4 字节；v1: 各 8 字节，duration 8 字节。
     */
    private static String readMvhd(FileChannel ch, long pos, long end) throws IOException {
        if (pos + 20 > end) return null; // v0 最小内容 4+8+4+4
        int version = (int) u8(ch, pos);
        long p = pos + 4; // 跳过 version(1)+flags(3)
        if (version == 1) {
            if (pos + 32 > end) return null; // v1 最小内容 4+16+4+8
            p += 16; // creation(8) + modification(8)
        } else {
            p += 8;  // creation(4) + modification(4)
        }
        long timescale = u32(ch, p);
        long duration = (version == 1) ? u64(ch, p + U32) : u32(ch, p + U32);
        if (timescale <= 0) return null;
        long sec = Math.round((double) duration / timescale);
        if (sec <= 0) return null;
        return formatHms(sec);
    }

    /**
     * build 155：从 HLS media playlist 文本累加 {@code #EXTINF} 得到总时长，返回 "HH:MM:SS"。
     * <p>
     * 每行形如 {@code #EXTINF:9.009,标题}（秒，可带小数；逗号后的标题可省略），逐行累加后四舍五入到整秒。
     * 与 {@link #parseMp4} 同一返回口径：失败返回 null，调用方保持原时长不变。
     * 单行非法（空 / 非数字 / 非正 / NaN）只跳过该行，不影响其他行；没有任何有效 #EXTINF → null。
     * 纯文本解析，不访问网络、不读文件。
     */
    public static String parseHlsPlaylist(String text) {
        if (text == null) return null;
        double sum = 0;
        int count = 0;
        for (String ln : text.split("\\r?\\n")) {
            String s = ln.trim();
            if (!s.startsWith("#EXTINF:")) continue;
            String body = s.substring("#EXTINF:".length());
            int comma = body.indexOf(',');
            if (comma >= 0) body = body.substring(0, comma);
            body = body.trim();
            if (body.isEmpty()) continue;
            try {
                double d = Double.parseDouble(body);
                if (d > 0 && !Double.isNaN(d) && !Double.isInfinite(d)) {
                    sum += d;
                    count++;
                }
            } catch (NumberFormatException ignored) {}
            // 异常/恶意 playlist 的防御：总秒数超过 int 上限（约 68 年）直接放弃，不继续累加
            if (sum > 2147483647.0) return null;
        }
        if (count == 0) return null;
        long sec = Math.round(sum);
        if (sec <= 0 || sec > 2147483647L) return null;
        return formatHms(sec);
    }

    /** 秒 → "HH:MM:SS"。 */
    private static String formatHms(long sec) {
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        return String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, s);
    }

    /** 读满 n 字节（FileChannel.read 不保证一次读满，EOF 返回 -1）；读不到就抛 EOFException。 */
    private static ByteBuffer readExact(FileChannel ch, long pos, int n) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN);
        long p = pos;
        while (b.hasRemaining()) {
            int r = ch.read(b, p);
            if (r <= 0) throw new EOFException("short read @" + pos);
            p += r;
        }
        b.flip();
        return b;
    }

    private static long u8(FileChannel ch, long pos) throws IOException {
        return readExact(ch, pos, 1).get() & 0xFFL;
    }

    private static long u32(FileChannel ch, long pos) throws IOException {
        return readExact(ch, pos, U32).getInt() & 0xFFFFFFFFL;
    }

    private static long u64(FileChannel ch, long pos) throws IOException {
        return readExact(ch, pos, 8).getLong();
    }

    private static String type(FileChannel ch, long pos) throws IOException {
        ByteBuffer b = readExact(ch, pos, U32);
        byte[] arr = new byte[U32];
        b.get(arr);
        return new String(arr, StandardCharsets.US_ASCII);
    }
}
