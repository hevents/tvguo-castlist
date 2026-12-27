package com.tvguo.castlist.mobile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 电视果 18090 HTTP API 的轻量封装（零第三方依赖）。
 * 所有操作都走电视果上的 TV 版服务，手机端不直接碰它的文件系统。
 */
public final class ApiClient {

    /** 下载进度回调，percent 为 0~100 */
    public interface Progress {
        void onProgress(int percent);
    }

    private final String base;

    public ApiClient(String ip) {
        this.base = "http://" + ip + ":18090";
    }

    /** GET 原始文本 */
    public String get(String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(20000);
        c.setRequestMethod("GET");
        try {
            int code = c.getResponseCode();
            // v26 P4-3: 4xx/5xx 必须把状态码带出来。原实现把错误响应体当正常正文返回，
            // 再交给 json() 解析——TV 返回 403（text/plain）或 404/405（空正文）时，
            // 界面上只剩「End of input at character 0」，分不清是 CSRF 拒绝、路由不存在还是服务异常。
            if (code >= 400) throw new IOException("HTTP " + code + errorDetail(c));
            InputStream in = c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    /** 错误响应里的可读原因：优先取 JSON 的 msg 字段，否则取正文前 120 字 */
    private static String errorDetail(HttpURLConnection c) {
        String body = "";
        try {
            InputStream ein = c.getErrorStream();
            if (ein != null) {
                try {
                    ByteArrayOutputStream eb = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = ein.read(buf)) > 0) {
                        eb.write(buf, 0, n);
                        if (eb.size() > 4096) break;
                    }
                    body = new String(eb.toByteArray(), "UTF-8").trim();
                } finally {
                    try { ein.close(); } catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) { }
        String msg = body;
        try {
            JSONObject o = new JSONObject(body);
            if (o.has("msg")) msg = o.optString("msg");
        } catch (Exception ignored) { }
        if (msg == null) msg = "";
        msg = msg.replace('\n', ' ').replace('\r', ' ').trim();
        if (msg.length() > 120) msg = msg.substring(0, 120);
        return msg.isEmpty() ? "" : ": " + msg;
    }

    /** GET JSON 对象 */
    public JSONObject json(String path) throws Exception {
        return new JSONObject(get(path));
    }

    /** v13-P3-2: 轻量探活（/api/jobs 短超时），确认设备可达；三态——
     *  有 HTTP 响应（任意状态码）= ALIVE；连接拒绝/不可路由 = UNREACHABLE；超时 = TIMEOUT */
    public static final int PROBE_ALIVE = 0, PROBE_UNREACHABLE = 1, PROBE_TIMEOUT = 2;
    public int probe() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/api/jobs").openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            c.setRequestMethod("GET");
            c.getResponseCode(); // 有响应即视为可达（旧 TV 无 /api/jobs 返回 404 也算可达）
            return PROBE_ALIVE;
        } catch (java.net.SocketTimeoutException e) {
            return PROBE_TIMEOUT; // 超时≠离线
        } catch (Exception e) {
            return PROBE_UNREACHABLE;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** GET JSON 数组 */
    public JSONArray array(String path) throws Exception {
        return new JSONArray(get(path));
    }

    /**
     * v1.4: 把电视果上的文件流写入调用方提供的 OutputStream，返回实际写入字节数。
     * 输出流由调用方创建并关闭 —— Android 10+ 是 MediaStore 的 Uri 输出流，
     * Android 9 及以下是公共 Movies 目录的 FileOutputStream，两者差异留在 MainActivity 处理。
     * 本方法只负责 HTTP 读取、进度回调与计数，不关心文件最终存在哪里。
     */
    public long download(String fileName, OutputStream os, Progress cb) throws IOException {
        String safe = new File(fileName).getName(); // 防路径穿越
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/file/" + enc(safe)).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(30000);
        try {
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            // HHZ.3 F1: 204/205 是「无正文」响应，绝不能当成 0 字节的成功下载，
            // 否则调用方会把已有的有效旧片替换成空文件。
            if (code == 204 || code == 205) {
                throw new IOException("HTTP " + code + " 无响应正文");
            }
            int total = c.getContentLength();
            InputStream in = c.getInputStream();
            byte[] buf = new byte[8192];
            int n;
            long done = 0;
            try {
                while ((n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    done += n;
                    if (cb != null && total > 0) cb.onProgress((int) (done * 100L / total));
                }
                os.flush();
            } finally {
                in.close();
            }
            // A08: 长度不符必须报错。否则短读 / 中断会被当成「保存成功」，
            // 调用方一旦据此覆盖旧片，旧副本就被截断成半截文件了。
            if (total > 0 && done != total) {
                throw new IOException("下载不完整 " + done + "/" + total);
            }
            // HHZ.3 F1: 0 字节也必须报错（total 未知时旧实现会放行）
            if (done <= 0) {
                throw new IOException("下载内容为空");
            }
            return done;
        } finally {
            c.disconnect();
        }
    }

    /** URL 编码（query 参数与路径文件名都用它） */
    public static String enc(String s) throws UnsupportedEncodingException {
        return URLEncoder.encode(s, "UTF-8");
    }
}
