package com.tvguo.castlist;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;

/**
 * build 160（v37 评审 P1-01）：断点续传「实体标识 + 长度」旁路落盘。
 *
 * 旧实现的续传实体校验（If-Range / ETag 变化检查）只活在内存 job 里——
 * 服务重启后新 job 没有旧断点的任何实体信息，206 直接拼接，
 * 可能把「旧断点 + 新实体」拼成一个等长假文件。
 *
 * 本类在断点文件旁持久化一份元数据（`<断点>.rmeta`，JSON：`{"v":实体标识,"len":总长}`）：
 *  - 下载启动时写入当前已知实体标识（ETag 优先，其次 Last-Modified）与总长；
 *  - 重启后续传前先读取核对：长度对不上或标识变化 → 整份重下，绝不拼接；
 *  - 断点被删除 / 发布成正式文件时，旁路 meta 成对回收（不留孤儿）。
 *
 * 与 P1-07 的 `.partial` 完整性标记同一设计哲学：不动 Store、不影响旧版本读索引。
 * 纯静态工具类，仅 WebServer 使用；命名/清理规则与 PartialMark 对齐。
 */
public final class ResumeMeta {

    /** 旁路 meta 后缀（挂在断点文件名之后，如 `xxx.mp4.part.7.rmeta`）。 */
    static final String SUFFIX = ".rmeta";

    private ResumeMeta() {}

    /** 文件名是否为本类旁路 meta。 */
    static boolean isMarker(String name) {
        return name != null && name.endsWith(SUFFIX);
    }

    /** 某文件的旁路 meta 文件名。 */
    static String markerName(String fileName) {
        return fileName + SUFFIX;
    }

    /** 从旁路 meta 文件名还原其宿主文件名。 */
    static String fileNameOf(String markerName) {
        if (markerName == null || !isMarker(markerName)) return markerName;
        return markerName.substring(0, markerName.length() - SUFFIX.length());
    }

    /** 某文件的旁路 meta File 对象。 */
    static File metaFile(File base) {
        return new File(base.getPath() + SUFFIX);
    }

    /**
     * 写入旁路 meta（原子：先写同目录临时文件再 rename）。
     * validator 可为空串（源不提供 ETag/Last-Modified）；len 可为 0（长度未知）。
     * 任何失败都静默忽略——meta 只是「能核对就核对」的增强，绝不能阻断下载本身。
     * build 167（v38 P1-01）：旧三参签名保留，按值推断 k；新调用走四参 write(..., kind)。
     */
    static void write(File base, String validator, long len) {
        write(base, validator, len, EntityTrust.classify(validator));
    }

    /**
     * build 167（v38 P1-01）：写 `{"v":校验器,"len":已核实总长(未知 0),"k":"etag"|"lm"|""}`。
     * k 一律按值实际分类（弱 ETag / 未知串 / 空串 → ""），不采信外部传入的不一致类型。
     */
    static void write(File base, String validator, long len, String kind) {
        if (base == null) return;
        File tmp = new File(base.getPath() + SUFFIX + ".tmp");
        File dst = metaFile(base);
        FileOutputStream fos = null;
        try {
            String v = validator == null ? "" : validator;
            String k = EntityTrust.classify(v);
            JSONObject o = new JSONObject();
            o.put("v", v);
            o.put("len", len < 0 ? 0 : len);
            o.put("k", k);
            fos = new FileOutputStream(tmp, false);
            fos.write(o.toString().getBytes("UTF-8"));
            fos.flush();
            fos.getFD().sync();
            fos.close();
            fos = null;
            if (tmp.renameTo(dst)) return;
            // rename 失败（极少见）：直写目标，损坏风险由 read 的容错兜底
            java.io.FileInputStream in = new java.io.FileInputStream(tmp);
            try { // build 161：异常时也关闭输入流（只读句柄不泄漏）
                fos = new FileOutputStream(dst, false);
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0) fos.write(b, 0, n);
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        } finally {
            if (fos != null) try { fos.close(); } catch (Exception ignored) {}
            if (tmp.exists()) tmp.delete();
        }
    }

    /**
     * 读取旁路 meta；宿主文件没有 meta、内容损坏或超长（>4096 字符，防异常文件拖垮内存）返回 null。
     * 返回的 JSONObject 含 "v"（实体标识，可为空串）与 "len"（总长，可为 0）。
     */
    static JSONObject read(File base) {
        if (base == null) return null;
        File m = metaFile(base);
        if (!m.isFile()) return null;
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(m), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[512];
            int n;
            while ((n = r.read(buf)) > 0) {
                sb.append(buf, 0, n);
                if (sb.length() > 4096) return null;
            }
            JSONObject o = new JSONObject(sb.toString());
            if (!o.has("v") && !o.has("len")) return null;
            // build 167（v38 P1-01）：旧文件缺 k 时按值推断（强 ETag → etag；合法 HTTP-date → lm）
            if (!o.has("k")) o.put("k", EntityTrust.classify(o.optString("v", "")));
            return o;
        } catch (Exception e) {
            return null;
        } finally {
            if (r != null) try { r.close(); } catch (Exception ignored) {}
        }
    }
}
