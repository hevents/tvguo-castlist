package com.tvguo.castlist;

import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;

/**
 * build 167（v38 评审 P1-01）：断点续传「可信实体依据」判定（纯静态，可 JVM 单测）。
 *
 * 规则（评审报告验收）：
 *   1. 强 ETag（形如 "..."，非 W/ 前缀）为第一优先，可用于 If-Range / 跨轮续传；
 *   2. 无强 ETag 时，合法 HTTP-date 的 Last-Modified + 已知实体总长可作次优依据；
 *   3. 弱 ETag（W/"..."）不可用于续传依据；空串 / 任意未知串一律不可信。
 *
 * 跨轮（.rmeta）与同任务 206 响应都必须回显与记录一致的校验器：
 *   强 ETag 比 ETag 相等；Last-Modified 比 Last-Modified 相等。
 */
public final class EntityTrust {

    public static final String KIND_ETAG = "etag";
    public static final String KIND_LM = "lm";
    public static final String KIND_NONE = "";

    private EntityTrust() { }

    private static String norm(String s) {
        return s == null ? "" : s.trim();
    }

    /** 强 ETag：双引号包裹且非 W/ 弱前缀。 */
    public static boolean isStrongEtag(String v) {
        String s = norm(v);
        if (s.length() < 2) return false;
        if (s.startsWith("W/") || s.startsWith("w/")) return false;
        return s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"';
    }

    /** 弱 ETag：W/ 前缀（不可作续传依据）。 */
    public static boolean isWeakEtag(String v) {
        String s = norm(v);
        return s.length() > 2 && (s.startsWith("W/") || s.startsWith("w/"));
    }

    /** 合法 HTTP-date（Last-Modified 常见三种格式，GMT 时区，严格解析）。 */
    public static boolean isLastModified(String v) {
        String s = norm(v);
        if (s.isEmpty()) return false;
        String[] patterns = {
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "EEEE, dd-MMM-yy HH:mm:ss zzz",
                "EEE MMM d HH:mm:ss yyyy"
        };
        for (int i = 0; i < patterns.length; i++) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(patterns[i], Locale.US);
                f.setLenient(false);
                f.setTimeZone(TimeZone.getTimeZone("GMT"));
                java.text.ParsePosition pos = new java.text.ParsePosition(0);
                f.parse(s, pos);
                if (pos.getIndex() == s.length() && pos.getErrorIndex() < 0) return true;
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    /** 值本身的种类：强 ETag → "etag"，合法 Last-Modified → "lm"，其余（含弱 ETag/空）→ ""。 */
    public static String classify(String v) {
        if (isStrongEtag(v)) return KIND_ETAG;
        if (isLastModified(v)) return KIND_LM;
        return KIND_NONE;
    }

    /** 是否具备可信类型（强 ETag 或合法 Last-Modified）。 */
    public static boolean isTrusted(String v) {
        return !classify(v).isEmpty();
    }

    /**
     * 结合 .rmeta 记录的 kind 归一化：
     * 旧文件缺 k 时按值推断；k 与值不一致时以实际分类为准（不可信则 ""）。
     */
    public static String kindOf(String v, String storedKind) {
        String c = classify(v);
        if (c.isEmpty()) return KIND_NONE;
        String k = norm(storedKind).toLowerCase(Locale.US);
        if (k.isEmpty()) return c;
        return k.equals(c) ? c : KIND_NONE;
    }

    /**
     * 该断点是否可用于续传：
     * 强 ETag 即可；Last-Modified 必须同时有已知实体总长 len > 0；弱 ETag/未知串不可用。
     */
    public static boolean usable(String v, String storedKind, long len) {
        String k = kindOf(v, storedKind);
        if (KIND_ETAG.equals(k)) return true;
        if (KIND_LM.equals(k)) return len > 0;
        return false;
    }

    /** 可作为 If-Range 的值（不可信返回 ""）。 */
    public static String ifRange(String v, String storedKind, long len) {
        return usable(v, storedKind, len) ? norm(v) : "";
    }

    /**
     * 从响应头挑选可信校验器：强 ETag 优先，其次合法 Last-Modified；弱 ETag 直接忽略。
     * @return [值, 种类]；无可信值返回 ["", ""]
     */
    public static String[] pick(String etag, String lastModified) {
        if (isStrongEtag(etag)) return new String[]{norm(etag), KIND_ETAG};
        if (isLastModified(lastModified)) return new String[]{norm(lastModified), KIND_LM};
        return new String[]{"", ""};
    }

    /** 响应是否回显了记录中的同一校验器（强 ETag 或 Last-Modified 一致）。 */
    public static boolean responseMatches(String savedV, String savedKind, String respEtag, String respLm) {
        String k = kindOf(savedV, savedKind);
        if (KIND_ETAG.equals(k)) {
            return isStrongEtag(respEtag) && norm(respEtag).equals(norm(savedV));
        }
        if (KIND_LM.equals(k)) {
            return isLastModified(respLm) && norm(respLm).equals(norm(savedV));
        }
        return false;
    }
}
