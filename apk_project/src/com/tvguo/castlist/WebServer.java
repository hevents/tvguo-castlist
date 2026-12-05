package com.tvguo.castlist;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.provider.Settings;
import android.os.Build;
import android.os.Debug;
import android.os.StatFs;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/**
 * 局域网 HTTP 服务（纯 ServerSocket 实现，零第三方依赖）。
 * 监听 0.0.0.0:18090，手机和 PC 同 WiFi 浏览器即可访问。
 *
 * 路由：
 *   GET /                 → 播放列表页（HTML）
 *   GET /api/list         → 记录 + 下载任务状态（JSON）
 *   GET /api/download?id=N → 触发后台下载
 *   GET /api/delete?name=X → 删除已下载文件（管理页用，不动历史记录）
 *   GET /api/deletefull?id=N → v30: 删文件 + 删播放历史（主页列表与手机版共用）
 *   GET /api/export       → 导出 JSON 原始数据
 *   GET /manage           → 文件管理（v24 起合并原 /downloads：大文件名/下载/收藏/排序/批量删除）
 *   GET /downloads        → 302 重定向到 /manage（兼容旧书签与旧链接）
 *   GET /play/xxx.mp4     → 边下边放播放页（HTML5 video）
 *   GET /file/xxx.mp4     → 提供已下载文件（支持 Range 断点续传）
 *
 * v4 新增：
 *   - startDownload() 提升为公开方法，供 Poller 抓到新片时自动触发（边投边下）
 *   - 下载前 StatFs 空间预检，不足则按最旧优先删除已下载文件（LRU 淘汰）
 *   - /play/ 播放页：Content-Disposition inline，浏览器边下边放
 */
public class WebServer implements Runnable {
    /** v44: SimpleDateFormat 构造昂贵且非线程安全，WebDAV 300 文件 PROPFIND 会 new 300 次。
     *  放外层静态实例 + synchronized（间隔调用，锁竞争可忽略）。
     *  注意 Java8 非静态内部类不能放 static 字段，必须放外层类。 */
    private static final java.text.SimpleDateFormat HTTP_DATE_FMT =
            new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US);
    static { HTTP_DATE_FMT.setTimeZone(java.util.TimeZone.getTimeZone("GMT")); }

    private static final int PORT = 18090;
    /** 下载后给系统预留的最小可用空间（2GB），低于此值就淘汰旧文件 */
    private static final long RESERVE_BYTES = 2L * 1024 * 1024 * 1024;
    private final Context ctx;
    private final Store store;
    private final File dlDir;
    private final Map<String, JSONObject> jobs = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    /** v17: 同一文件名的下载互斥锁，防止不同 id（同标题/重投屏）并发写坏同一个文件 */
    private final Map<String, Object> fileLocks = new ConcurrentHashMap<>();

    private Object lockFor(String fname) {
        Object cur = fileLocks.get(fname);
        if (cur == null) {
            Object neo = new Object();
            Object prev = fileLocks.putIfAbsent(fname, neo);
            cur = (prev == null) ? neo : prev;
        }
        return cur;
    }
    private ServerSocket server;
    private volatile boolean running = false;

    // v27: APK 上传安装。安装结果由系统广播回写到此静态字段，供 /api/installstatus 查询
    private static final String INSTALL_ACTION = "com.tvguo.castlist.APK_INSTALLED";
    private static volatile String lastInstallStatus = "idle";
    private static volatile String lastInstallName = "";

    /** v27: 供 InstallResultReceiver（Manifest 静态注册）回写安装结果 */
    public static void setInstallResult(String status, String name) {
        lastInstallStatus = status;
        if (name != null && !name.isEmpty()) lastInstallName = name;
    }

    public WebServer(Context ctx) {
        this.ctx = ctx;
        this.store = Store.getInstance(ctx);
        // 下载目录：app 外部私有目录，Android 11 无需存储权限即可读写
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        this.dlDir = new File(base, "downloads");
        if (!dlDir.exists()) dlDir.mkdirs();
    }

    @Override
    public void run() {
        running = true;
        try {
            server = new ServerSocket(PORT);
            Log.i("CastList", "HTTP server listening on 0.0.0.0:" + PORT);
            Log.i("CastList", "download dir: " + dlDir.getAbsolutePath());
            while (running) {
                try {
                    Socket s = server.accept();
                    pool.execute(new Handler(s));
                } catch (SocketException e) {
                    if (running) Log.w("CastList", "accept: " + e.getMessage());
                    break;
                }
            }
        } catch (Exception e) {
            Log.e("CastList", "HTTP server fatal: " + e.getMessage());
        }
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        pool.shutdownNow();
    }

    /**
     * 让电视果系统播放器播放本机已下载的文件（v10）。
     * 原理：向本机 DLNA AVTransport (127.0.0.1:39620) 发 SetAVTransportURI，
     * URI 指向本 HTTP 服务的 /file/xxx（电视果自己拉自己的 18090 端口），再发 Play。
     * 实测 2026-11-24：TVGuoPlayer 的 ijkplayer 能正常打开该 URL 并播放。
     * @return null 表示成功，否则返回错误信息
     */
    public String playOnTv(String name) {
        if (name == null || name.isEmpty()) return "文件名不能为空";
        File f = new File(dlDir, new File(name).getName()); // getName 防路径穿越
        if (!f.isFile()) return "文件不存在: " + name;
        String uri = "http://" + localIp() + ":" + PORT + "/file/" + urlEncode(f.getName());
        try {
            soapDlna("SetAVTransportURI",
                    "<CurrentURI>" + esc(uri) + "</CurrentURI>"
                            + "<CurrentURIMetaData></CurrentURIMetaData>");
            soapDlna("Play", "<Speed>1</Speed>");
            Log.i("CastList", "play on TV: " + f.getName());
            return null; // 成功
        } catch (Exception e) {
            Log.w("CastList", "play on TV fail: " + e.getMessage());
            return "播放失败: " + e.getMessage();
        }
    }

    /**
     * v11 开机自动重播：从投屏记录倒序找最近一条"本地已有完整文件"的视频，投回电视从头播。
     * 整机重启会清空 DLNA 播放会话，无法知道"刚才播到哪一帧"，故用最近下载的本地文件近似。
     * @return 成功播放的文件名；无可播文件或 DLNA 失败返回 null
     */
    public String resumeLastPlayed() {
        JSONArray arr = store.all();
        for (int i = arr.length() - 1; i >= 0; i--) {
            JSONObject r = arr.optJSONObject(i);
            if (r == null) continue;
            String title = r.optString("title", "");
            if (title.isEmpty() || "(无标题)".equals(title)) continue;
            String fn = safeFilename(title) + ".mp4";
            File f = new File(dlDir, fn);
            // 小于 100KB 的多半是下载中断的残片，跳过
            if (f.isFile() && f.length() > 100L * 1024) {
                String err = playOnTv(fn);
                if (err == null) {
                    Log.i("CastList", "auto resume played: " + fn);
                    return fn;
                }
                Log.w("CastList", "auto resume play fail: " + err);
                return null; // DLNA 调用失败就别再试别的，避免乱切
            }
        }
        Log.i("CastList", "auto resume: no local file found");
        return null;
    }

    /** 调用本机 DLNA AVTransport SOAP 动作（SetAVTransportURI / Play 等） */
    private String soapDlna(String action, String extraParams) throws IOException {
        String body = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                + "<u:" + action + " xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                + "<InstanceID>0</InstanceID>" + extraParams
                + "</u:" + action + "></s:Body></s:Envelope>";
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:39620/"
                    + "_urn:schemas-upnp-org:service:AVTransport_control");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            conn.setRequestProperty("SOAPACTION",
                    "\"urn:schemas-upnp-org:service:AVTransport:1#" + action + "\"");
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            is.close();
            return new String(baos.toByteArray(), "UTF-8");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 后台下载指定 id（支持断点续传：已存在文件则续写）。
     * 公开方法：Web 手动下载 与 Poller 自动下载 共用同一套逻辑。
     * v12：HEAD 探测真实长度避免 HTTP 416；416 自动删残片重下；HLS(m3u8) 走分片合并。
     */
    public void startDownload(final String id, final JSONObject rec) {
        // 防重复：同一 id 正在下载就直接忽略（自动+手动并发时的双保险）
        JSONObject cur = jobs.get(id);
        if (cur != null && "downloading".equals(cur.optString("status"))) return;

        JSONObject j = new JSONObject();
        try {
            j.put("status", "downloading");
            j.put("msg", "准备中…");
            j.put("file", "");
            // v18: 设备状态页要用的初始字段
            j.put("size", 0);
            j.put("total", 0);
            j.put("speed", 0);
            j.put("progress", -1);
            j.put("retry", 0);
            j.put("retrying", false);
        } catch (Exception ignored) {}
        jobs.put(id, j);

        pool.execute(new Runnable() {
            @Override
            public void run() {
                String fname = rec.optString("title", "video");
                try {
                    String url = rec.optString("video_url", "");
                    String title = rec.optString("title", "video");
                    fname = safeFilename(title) + ".mp4";
                    // v17: 同文件名串行化。两个 id 指向同一视频时，后一个等前一个完成后
                    //      走 downloadProgressive 的 "already complete" 快路径，不再重写文件。
                    synchronized (lockFor(fname)) {
                        File out = new File(dlDir, fname);

                        // v12: HLS 分片流 → 单独走 m3u8 合并逻辑（传 id 做临时文件名，防同标题并发冲突）
                        if (url.toLowerCase(Locale.US).contains("m3u8")) {
                            long size = downloadHls(url, out, id);
                            JSONObject done = new JSONObject();
                            done.put("status", "done");
                            done.put("file", fname);
                            done.put("size", size);
                            done.put("msg", "完成(HLS)");
                            jobs.put(id, done);
                            Log.i("CastList", "HLS download done: " + fname + " " + size + "B");
                            return;
                        }

                        long total = downloadProgressive(url, out, j);

                        JSONObject done = new JSONObject();
                        done.put("status", "done");
                        done.put("file", fname);
                        done.put("size", total);
                        done.put("total", total);
                        done.put("progress", 100);
                        done.put("speed", 0);
                        done.put("retrying", false);
                        done.put("msg", "完成");
                        jobs.put(id, done);
                        Log.i("CastList", "download done: " + fname + " " + total + "B");
                    }
                } catch (final Exception e) {
                    JSONObject err = new JSONObject();
                    try {
                        err.put("status", "error");
                        err.put("msg", "失败: " + e.getMessage());
                        // v17: 带上当前文件实际大小，网页可直接看到下了多少
                        File partial = new File(dlDir, new File(fname).getName());
                        if (partial.exists()) err.put("size", partial.length());
                    } catch (Exception ignored) {}
                    jobs.put(id, err);
                    Log.w("CastList", "download fail: " + e.getMessage());
                } finally {
                    // v17: 锁对象常驻 map（同名复用），这里不 remove，避免等待线程拿到不同锁
                }
            }
        });
    }

    /**
     * v12: 普通 HTTP(S) 文件下载，带断点续传 + 416 自愈。
     * 流程：HEAD 探测远端真实长度 → 本地文件比远端小才带 Range 续传；
     * 若服务端不支持 HEAD/长度未知，则退回"有残片即续传"，遇 416 删残片整文件重下一次。
     * @return 最终文件总字节数
     */
    private long downloadProgressive(String url, File out, JSONObject job) throws IOException {
        long remoteLen = probeContentLength(url);
        // v18: 把远端总长度写进 job，设备状态页据此算进度条
        if (job != null && remoteLen > 0) {
            try { job.put("total", remoteLen); } catch (Exception ignored) {}
        }
        long exist = out.exists() ? out.length() : 0;

        // v17: 已下满直接返回，不再删掉重下（避免同标题重复任务白下一遍）
        if (remoteLen > 0 && exist == remoteLen) {
            Log.i("CastList", "already complete: " + out.getName() + " " + exist + "B");
            return exist;
        }
        // v18 修复：HEAD 失败（remoteLen<=0，常见原因：直链过期返回 403）时**绝不删本地文件**。
        // 旧逻辑把"长度未知但有残片"也当垃圾删，导致用失效直链重试时把已下好的文件删掉。
        // 现在只有明确知道远端长度、且本地文件比远端大（数据错乱/URL 更换）时才删。
        boolean resume = remoteLen > 0 && exist > 0 && exist < remoteLen;
        if (exist > 0 && remoteLen > 0 && !resume) {
            Log.w("CastList", "discard oversized partial: " + out.getName()
                    + " local=" + exist + " remote=" + remoteLen);
            if (!out.delete()) Log.w("CastList", "delete stale failed");
            exist = 0;
        } else if (exist > 0 && remoteLen <= 0) {
            Log.w("CastList", "remote length unknown, KEEP local file and try resume: "
                    + out.getName() + " local=" + exist);
        }

        // v17: 长度探测失败时尽力下载一次，不做重试（无从判断是否下满）
        if (remoteLen <= 0) {
            long t = doHttpDownload(url, out, exist, job);
            if (t < 0) {
                // 416：本地残片与服务端对不上，删掉整文件重下一次（仅此情况才删）
                Log.w("CastList", "416 with unknown length, retry whole file: " + out.getName());
                if (out.exists() && !out.delete()) throw new IOException("无法删除残片");
                t = doHttpDownload(url, out, 0, job);
                if (t < 0) throw new IOException("HTTP 416（长度未知，整文件重试仍失败）");
            }
            return t;
        }

        // v17: 自动重试循环。西瓜等 CDN 大文件常每传 100~200MB 断一次（timeout /
        //      Connection reset），旧版一次失败就永久 error 导致"下载不全"。
        //      现在失败后从磁盘实际大小续传，直到下满 remoteLen 为止。
        final int MAX_RETRY = 30;
        int retry = 0;
        long total = exist;
        while (total < remoteLen) {
            try {
                total = doHttpDownload(url, out, total, job);
            } catch (Exception e) {
                long disk = out.exists() ? out.length() : 0;
                retry++;
                // v18: 重试状态写进 job，「设备状态」页能看到"正在重试第 N 次"
                if (job != null) {
                    try {
                        job.put("retry", retry);
                        job.put("retrying", true);
                        job.put("size", disk);
                        job.put("speed", 0);
                        job.put("msg", "连接中断，重试第 " + retry + " 次…");
                    } catch (Exception ignored) {}
                }
                Log.w("CastList", "download interrupted #" + retry + ": " + e.getMessage()
                        + " (disk=" + disk + "/" + remoteLen + ")");
                total = disk;
                if (retry >= MAX_RETRY) {
                    throw new IOException("下载失败(重试" + retry + "次, " + total + "/"
                            + remoteLen + "): " + e.getMessage());
                }
            try { Thread.sleep(1500); } catch (InterruptedException ignored) { break; }
            if (job != null) { try { job.put("retrying", false); } catch (Exception ignored) {} }
            continue;
        }
        if (job != null) { try { job.put("retrying", false); } catch (Exception ignored) {} }
        if (total < 0) {
                // 探测失准收到 416：删残片整文件重下一次
                Log.w("CastList", "416 fallback: delete and redownload whole file");
                if (out.exists() && !out.delete()) throw new IOException("无法删除残片");
                total = 0;
            }
            if (total >= remoteLen) break;
            // 连接正常关闭但没下满：当作一次中断重试，避免误报"完成"
            retry++;
            if (job != null) {
                try {
                    job.put("retry", retry);
                    job.put("retrying", true);
                    job.put("size", total);
                    job.put("msg", "传输未完成，重试第 " + retry + " 次…");
                } catch (Exception ignored) {}
            }
            Log.w("CastList", "short read, retry #" + retry + ": " + total + "/" + remoteLen);
            if (retry >= MAX_RETRY) {
                throw new IOException("下载不完整(" + total + "/" + remoteLen + "), 重试仍失败");
            }
            try { Thread.sleep(1500); } catch (InterruptedException ignored) { break; }
        }

        // v17: 完成校验 —— 实际大小必须等于远端长度，否则绝不报"完成"
        if (total < remoteLen) {
            throw new IOException("下载不完整 " + total + "/" + remoteLen);
        }
        if (job != null) { try { job.put("retrying", false); } catch (Exception ignored) {} }
        return total;
    }

    /** 读取远端 Content-Length；HEAD 失败或未知返回 -1（不阻断下载） */
    private long probeContentLength(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            int code = c.getResponseCode();
            if (code >= 200 && code < 400) {
                String len = c.getHeaderField("Content-Length");
                if (len != null) return Long.parseLong(len);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return -1;
    }

    /**
     * 执行一次 HTTP(S) 下载。exist>0 时带 Range 续写。
     * @return 最终文件总字节数；-1 表示收到 416（调用方删除残片重试）
     */
    private long doHttpDownload(String url, File out, long exist) throws IOException {
        return doHttpDownload(url, out, exist, null);
    }

    /**
     * v18: 带进度回调的下载。j 非空时每 ~1 秒写入 size/speed/progress，
     * 供「设备状态」页展示：已下多少、网速、进度百分比。失败/中断不影响返回语义。
     */
    private long doHttpDownload(String url, File out, long exist, JSONObject j) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (exist > 0) conn.setRequestProperty("Range", "bytes=" + exist + "-");

            int code = conn.getResponseCode();
            if (code == 416) return -1; // 交给调用方删残片重下
            if (code >= 400) throw new IOException("HTTP " + code);

            long need = -1;
            try { need = Long.parseLong(conn.getHeaderField("Content-Length")); }
            catch (Exception ignored) {}
            ensureSpace(need, out);

            // v17: 用 try-finally 保证中断时也 flush+close，残留字节完整落盘供下次续传
            InputStream is = null;
            FileOutputStream fos = null;
            try {
                is = conn.getInputStream();
                fos = new FileOutputStream(out, exist > 0);
                byte[] buf = new byte[65536];
                int n;
                long total = exist;
                // v18: 网速/进度采样窗口（每 1 秒算一次，避免频繁写 JSON）
                long t0 = System.currentTimeMillis(), b0 = total;
                long remote = (need > 0) ? (exist + need) : j == null ? 0 : j.optLong("total", 0);
                if (j != null) { try { j.put("total", remote); } catch (Exception ignored) {} }
                while ((n = is.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    total += n;
                    if (j != null) {
                        long now = System.currentTimeMillis();
                        if (now - t0 >= 1000) {
                            long speed = (total - b0) * 1000 / Math.max(1, now - t0);
                            int pct = remote > 0 ? (int) (total * 100 / remote) : -1;
                            try {
                                j.put("size", total);
                                j.put("speed", speed);
                                if (pct >= 0) j.put("progress", Math.min(100, pct));
                            } catch (Exception ignored) {}
                            t0 = now; b0 = total;
                        }
                    }
                }
                fos.flush();
                if (j != null) {
                    try {
                        j.put("size", total);
                        if (remote > 0) j.put("progress", 100);
                    } catch (Exception ignored) {}
                }
                return total;
            } finally {
                if (fos != null) try { fos.close(); } catch (Exception ignored) {}
                if (is != null) try { is.close(); } catch (Exception ignored) {}
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * v12: HLS(m3u8) 下载。支持 master playlist（选第一个变体）+ media playlist；
     * 逐个下载 .ts 分片并按序拼接成 .mp4（MPEG-TS 容器可直接二进制拼接，ijkplayer/VLC 可播）。
     * 加密(EXT-X-KEY)流不支持，明确报错。
     * v13: 临时文件名带 id 防同标题并发写坏；整体 15 分钟超时防卡死。
     * @return 写入的总字节数
     */
    private long downloadHls(String masterUrl, File out, String taskId) throws IOException {
        String text = httpGetText(masterUrl);
        if (text == null || text.trim().isEmpty()) throw new IOException("m3u8 为空");

        // master playlist：含 EXT-X-STREAM-INF，取第一个变体 URL
        String mediaUrl = masterUrl;
        if (text.contains("#EXT-X-STREAM-INF")) {
            String first = null;
            for (String ln : text.split("\\r?\\n")) {
                String s = ln.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                first = s;
                break;
            }
            if (first == null) throw new IOException("master playlist 无变体");
            mediaUrl = resolveUrl(masterUrl, first);
            text = httpGetText(mediaUrl);
            if (text == null) throw new IOException("变体 playlist 拉取失败");
        }
        if (text.contains("#EXT-X-KEY")) throw new IOException("加密 HLS(EXT-X-KEY) 暂不支持");

        // 收集分片 URL
        List<String> segs = new ArrayList<String>();
        for (String ln : text.split("\\r?\\n")) {
            String s = ln.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            segs.add(resolveUrl(mediaUrl, s));
        }
        if (segs.isEmpty()) throw new IOException("m3u8 无分片");
        Log.i("CastList", "HLS segments: " + segs.size());

        ensureSpace(segs.size() * 2L * 1024 * 1024, out); // 粗估：每分片 2MB 预检
        // v13: 临时文件名带任务 id——两个同标题 HLS 并发时各写各的，不互相破坏
        File tmp = new File(dlDir, safeFilename(out.getName()) + ".part." + taskId);
        FileOutputStream fos = new FileOutputStream(tmp, false);
        long total = 0;
        long deadline = System.currentTimeMillis() + 15L * 60 * 1000; // 整体 15 分钟超时
        byte[] buf = new byte[65536];
        try {
            for (int i = 0; i < segs.size(); i++) {
                if (System.currentTimeMillis() > deadline) throw new IOException("HLS 下载超时(15分钟)");
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(segs.get(i)).openConnection();
                    c.setConnectTimeout(12000);
                    c.setReadTimeout(20000);
                    c.setRequestProperty("User-Agent", "Mozilla/5.0");
                    if (c.getResponseCode() >= 400) throw new IOException("分片 " + i + " HTTP " + c.getResponseCode());
                    InputStream is = c.getInputStream();
                    int n;
                    while ((n = is.read(buf)) > 0) { fos.write(buf, 0, n); total += n; }
                    is.close();
                } finally {
                    if (c != null) c.disconnect();
                }
            }
        } finally {
            fos.close();
        }
        if (!tmp.renameTo(out)) {
            if (out.exists()) out.delete();
            tmp.renameTo(out);
        }
        return total;
    }

    /** HTTP GET 文本（m3u8），失败返回 null */
    private String httpGetText(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (c.getResponseCode() >= 400) return null;
            InputStream is = c.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = is.read(b)) > 0) baos.write(b, 0, n);
            is.close();
            return new String(baos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 相对 URL 转绝对 URL */
    private static String resolveUrl(String base, String ref) throws MalformedURLException {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref;
        URL b = new URL(base);
        if (ref.startsWith("/")) return b.getProtocol() + "://" + b.getHost()
                + (b.getPort() > 0 ? ":" + b.getPort() : "") + ref;
        String path = b.getPath();
        int slash = path.lastIndexOf('/');
        String dir = (slash >= 0 ? path.substring(0, slash + 1) : "/");
        return b.getProtocol() + "://" + b.getHost()
                + (b.getPort() > 0 ? ":" + b.getPort() : "") + dir + ref;
    }

    /**
     * v18: 判断某个已下载文件是否被收藏。
     * 下载文件名规则是 safeFilename(title)+".mp4"，反查收藏记录即可。
     */
    private boolean isFavoriteFile(File f) {
        // v21: 复用预计算集合，避免每次遍历全部记录（旧实现 224×407 导致 /api/files 慢 14 秒）
        return favoriteFileNames().contains(f.getName());
    }

    /**
     * 空间预检：若可用空间 - 本次需要 < 预留阈值，淘汰已下载文件直到空间足够。
     * v18 两级删除：先删「未收藏」的（最旧优先），全删完还不够才删「收藏」的（最旧优先）。
     * exclude 是当前正在写的文件，跳过。
     */
    private synchronized void ensureSpace(long required, File exclude) {
        try {
            StatFs sf = new StatFs(dlDir.getPath());
            long avail = sf.getAvailableBytes();
            if (required < 0) required = 0;
            if (avail - required >= RESERVE_BYTES) return; // 空间充足，直接返回
            Log.w("CastList", "low space: avail=" + avail + " need=" + required
                    + " reserve=" + RESERVE_BYTES + " -> cleanup (non-favorite first)");

            File[] fs = dlDir.listFiles();
            if (fs == null) return;
            List<File> plain = new ArrayList<File>();   // 未收藏：优先删
            List<File> fav = new ArrayList<File>();     // 收藏：最后才删
            String excludePath = exclude == null ? "" : exclude.getAbsolutePath();
            for (File f : fs) {
                if (!f.isFile() || f.getAbsolutePath().equals(excludePath)) continue;
                if (isFavoriteFile(f)) fav.add(f); else plain.add(f);
            }
            Comparator<File> oldestFirst = new Comparator<File>() {
                public int compare(File a, File b) {
                    return Long.compare(a.lastModified(), b.lastModified());
                }
            };
            Collections.sort(plain, oldestFirst);
            Collections.sort(fav, oldestFirst);

            // 第一轮：未收藏文件（最旧先删）
            for (File f : plain) {
                if (avail - required >= RESERVE_BYTES) break;
                long sz = f.length();
                if (f.delete()) {
                    avail += sz;
                    Log.i("CastList", "space cleanup [plain] deleted: " + f.getName() + " " + sz + "B");
                }
            }
            // 第二轮：仍不够才动收藏文件（最旧先删）
            if (avail - required < RESERVE_BYTES && !fav.isEmpty()) {
                Log.w("CastList", "still low space after plain cleanup -> deleting FAVORITE files");
                for (File f : fav) {
                    if (avail - required >= RESERVE_BYTES) break;
                    long sz = f.length();
                    if (f.delete()) {
                        avail += sz;
                        Log.i("CastList", "space cleanup [favorite] deleted: " + f.getName() + " " + sz + "B");
                    }
                }
            }
        } catch (Exception e) {
            Log.w("CastList", "ensureSpace: " + e.getMessage());
        }
    }

    /** 单个 HTTP 连接的处理器 */
    private class Handler implements Runnable {
        private final Socket socket;
        Handler(Socket s) { this.socket = s; }

        /**
         * v27: 从 InputStream 逐字节读一行。
         * 不用 BufferedReader 是为了避免它预读缓冲把 POST body 的二进制字节吞掉，
         * 导致 APK 上传文件损坏。
         */
        private String readLineBytes(InputStream in) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) != -1) {
                if (c == '\n') break;
                if (c != '\r') buf.write(c);
            }
            if (buf.size() == 0 && c == -1) return null;
            return new String(buf.toByteArray(), "UTF-8");
        }

        @Override
        public void run() {
            try {
                socket.setSoTimeout(10000);
                InputStream in = socket.getInputStream();

                // 解析请求行：GET /path?a=b HTTP/1.1
                String line = readLineBytes(in);
                if (line == null || line.isEmpty()) { socket.close(); return; }
                String[] parts = line.split("\\s+");
                if (parts.length < 2) { socket.close(); return; }
                String method = parts[0];
                String target = parts[1];

                // 读取请求头，保存 Range / Content-Length 等字段
                headers.clear();
                while ((line = readLineBytes(in)) != null && !line.isEmpty()) {
                    fillHeaders(line);
                }

                String path = target;
                String query = "";
                int q = target.indexOf('?');
                if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }

                // v41 安全：写接口拒绝跨站请求（CSRF）。
                // 手机 App / DLNA / WebDAV 不发送 Origin/Sec-Fetch-Site，照常放行；
                // 浏览器跨站 <img>/<form> 会带 Sec-Fetch-Site: cross-site 或异源 Origin，拦下。
                if (isWriteApi(path) && csrfBlocked()) {
                    send("HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain; charset=utf-8\r\n"
                            + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                    return;
                }

                if ("GET".equals(method) || "HEAD".equals(method)) {
                    routeGet(path, query);
                } else if ("OPTIONS".equals(method) || "PROPFIND".equals(method)) {
                    // v22: WebDAV —— Windows 资源管理器映射网络驱动器用
                    routeWebDav(method, path);
                } else if ("POST".equals(method)) {
                    // v27: 电脑上传 APK 到电视果
                    routePost(path, query, in);
                } else {
                    send("HTTP/1.1 405 Method Not Allowed\r\nAllow: GET, HEAD, OPTIONS, PROPFIND, POST\r\nContent-Length: 0\r\n\r\n");
                }
            } catch (Exception e) {
                Log.w("CastList", "handler: " + e.getMessage());
            } finally {
                try { socket.close(); } catch (Exception ignored) {}
            }
        }

        private void routeGet(String path, String query) throws IOException {
            if (path.equals("/api/list")) {
                JSONObject js = new JSONObject();
                try {
                    js.put("records", store.all());
                    JSONObject jjobs = new JSONObject();
                    for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
                        jjobs.put(e.getKey(), e.getValue());
                    }
                    js.put("jobs", jjobs);
                    js.put("dlDir", dlDir.getAbsolutePath());
                    js.put("freeBytes", freeBytes());
                    js.put("totalBytes", totalBytes());
                    js.put("usedBytes", usedBytes());
                    js.put("downloadBytes", downloadBytes());
                    js.put("fileCount", fileCount());
                    // v34: 移除 aliasHost（tvguo.com 别名不可访问，只保留真实地址）
                    js.put("realUrl", "http://" + localIp() + ":" + PORT);
                    js.put("resumeOnBoot", store.isResumeOnBoot()); // v16: 开机自动重播开关状态
                } catch (Exception ignored) {}
                sendJson(js.toString());

            } else if (path.equals("/api/download")) {
                String id = param(query, "id");
                JSONObject rec = store.find(id);
                if (rec == null) {
                    sendJson("{\"ok\":false,\"msg\":\"记录不存在\"}");
                    return;
                }
                JSONObject cur = jobs.get(id);
                if (cur != null && "downloading".equals(cur.optString("status"))) {
                    sendJson("{\"ok\":false,\"msg\":\"已在下载中\"}");
                    return;
                }
                startDownload(id, rec);
                sendJson("{\"ok\":true,\"msg\":\"已开始下载\"}");

            } else if (path.equals("/api/delete")) {
                String name = param(query, "name");
                File f = new File(dlDir, new File(name).getName()); // getName 防路径穿越
                boolean ok = f.exists() && f.isFile() && f.delete();
                sendJson("{\"ok\":" + ok + "}");

            } else if (path.equals("/api/deletefull")) {
                // v31: 完整删除（级联）—— 删下载文件 + 所有指向该文件的播放历史记录。
                // 同一视频多次投屏会产生多条记录，但下载文件名相同（safeFilename(title)+".mp4"）。
                // 只删一条会留下"有记录没文件"的孤儿；这里按文件名把所有关联记录一起删掉。
                String id = param(query, "id");
                JSONObject rec = store.find(id);
                if (rec == null) {
                    sendJson("{\"ok\":false,\"msg\":\"记录不存在\"}");
                    return;
                }
                String fn = safeFilename(rec.optString("title", "video")) + ".mp4";
                File f = new File(dlDir, new File(fn).getName()); // getName 防路径穿越

                // 遍历全部记录，收集所有指向同一文件的 id（标题经 safeFilename 后同名即视为同一文件）
                List<String> ids = new ArrayList<String>();
                JSONArray all = store.all();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject r = all.optJSONObject(i);
                    if (r == null) continue;
                    if (fn.equals(safeFilename(r.optString("title", "video")) + ".mp4")) {
                        ids.add(String.valueOf(r.optInt("id")));
                    }
                }
                // 先删文件，再批量删记录（记录是文件的索引，文件没了这些记录就是孤儿）
                boolean fileDeleted = !f.exists() || (f.isFile() && f.delete());
                for (String rid : ids) jobs.remove(rid); // 清内存态任务
                int deleted = store.deleteIds(ids);
                sendJson("{\"ok\":" + (fileDeleted && deleted > 0)
                        + ",\"fileDeleted\":" + fileDeleted
                        + ",\"deletedCount\":" + deleted
                        + ",\"recordDeleted\":" + (deleted > 0) + "}");

            } else if (path.equals("/api/setresume")) {
                // v16: 开机自动重播开关。on=1 开 / on=0 关；空参数返回当前状态
                String on = param(query, "on");
                if (!on.isEmpty()) store.setResumeOnBoot("1".equals(on) || "true".equalsIgnoreCase(on));
                sendJson("{\"ok\":true,\"resumeOnBoot\":" + store.isResumeOnBoot() + "}");

            } else if (path.equals("/api/favorite")) {
                // v18: 收藏/取消收藏。id=N&on=1|0；切换后 SSE 指纹变化会自动同步各标签页
                String id = param(query, "id");
                String on = param(query, "on");
                boolean want = "1".equals(on) || "true".equalsIgnoreCase(on);
                boolean ok = store.setFavorite(id, want);
                sendJson("{\"ok\":" + ok + ",\"favorite\":" + store.isFavorite(id) + "}");

            } else if (path.equals("/api/favfile")) {
                // v24: 管理页按「文件名」切换收藏。同标题多次投屏可能有多条记录指向同一 mp4，
                //      必须统一切换，否则"取消一条、另一条仍收藏"会让文件仍显示 ★。
                String name = param(query, "name");
                String on = param(query, "on");
                boolean want = "1".equals(on) || "true".equalsIgnoreCase(on);
                int n = 0;
                JSONArray arr = store.all();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null) continue;
                    String fn = safeFilename(r.optString("title", "video")) + ".mp4";
                    if (fn.equals(name) && store.setFavorite(String.valueOf(r.optInt("id")), want)) n++;
                }
                // n=0 表示该文件没有对应投屏记录（手工拷入等），无法标记收藏，前端会提示
                sendJson("{\"ok\":" + (n > 0) + ",\"count\":" + n + ",\"favorite\":" + want + "}");

            } else if (path.equals("/api/favorites")) {
                // v18: 收藏记录列表（JSON），供收藏页排序展示
                sendJson(favoritesJson(param(query, "sort")).toString());

            } else if (path.equals("/api/files")) {
                // v18: 已下载文件清单（含收藏标记），供管理页按名称/大小/日期排序
                sendJson(filesJson(param(query, "sort")).toString());

            } else if (path.equals("/api/deletebatch")) {
                // v18: 批量删除。names=urlEncode(name1)|urlEncode(name2)|...；返回成功/失败计数
                String names = param(query, "names");
                int ok = 0, fail = 0;
                if (!names.isEmpty()) {
                    for (String enc : names.split("\\|")) {
                        if (enc.isEmpty()) continue;
                        File f = new File(dlDir, new File(urlDecode(enc)).getName()); // getName 防路径穿越
                        if (f.exists() && f.isFile() && f.delete()) ok++; else fail++;
                    }
                }
                sendJson("{\"ok\":" + (fail == 0) + ",\"deleted\":" + ok + ",\"failed\":" + fail + "}");

            } else if (path.equals("/api/playontv")) {
                // v10: 让电视果系统播放器播放本机已下载文件
                String name = param(query, "name");
                String err = playOnTv(name);
                if (err == null) {
                    sendJson("{\"ok\":true,\"msg\":\"已在电视果播放\"}");
                } else {
                    // v41 安全：JSON 上下文必须用 JSON 转义，esc() 只转 HTML，会破坏 JSON 结构
                    sendJson("{\"ok\":false,\"msg\":" + JSONObject.quote(String.valueOf(err)) + "}");
                }

            } else if (path.equals("/api/events")) {
                // SSE 订阅：长连接，数据变化才推送；浏览器局部更新，不整页刷新
                serveEvents();

            } else if (path.equals("/api/export")) {
                sendJson(store.all().toString());

            } else if (path.equals("/api/sysinfo")) {
                // v19: 系统实时信息（CPU / 内存 / 温度 / 负载），供设备状态页展示
                sendJson(sysInfoJson().toString());

            } else if (path.equals("/api/installstatus")) {
                // v27: 查询最近一次 APK 安装结果
                JSONObject js = new JSONObject();
                try {
                    js.put("status", lastInstallStatus);
                    js.put("name", lastInstallName);
                } catch (Exception ignored) {}
                sendJson(js.toString());

            } else if (path.equals("/api/opensettings")) {
                // v28b: 电视果没有通知栏，且无界面前台服务无法直接 startActivity。
                //      不再伪装成"已发出通知"，明确告知用户走 DevEnabler / 一键开 ADB。
                Log.w("CastList", "opensettings called but unavailable on this ROM");
                sendJson("{\"ok\":false,\"msg\":\"电视果没有通知栏，网页无法直接拉起系统设置页；首次请用桌面 DevEnabler 按钮 5 开启调试模式，重启后用上方「一键开 USB 调试」\"}");

            } else if (path.equals("/api/setadb")) {
                // v28: 有 WRITE_SECURE_SETTINGS 时直接写 ADB_ENABLED，
                //      省掉每次重启进「开发者选项」手动开 USB 调试。
                String on = param(query, "on");
                boolean enable = !"0".equals(on);
                String err = null;
                try {
                    Settings.Global.putInt(ctx.getContentResolver(),
                            Settings.Global.ADB_ENABLED, enable ? 1 : 0);
                    // 尽力同步 TCP 端口属性；app 进程可能无权限 setprop，失败不影响 ADB_ENABLED
                    try {
                        Class<?> sp = Class.forName("android.os.SystemProperties");
                        sp.getMethod("set", String.class, String.class)
                                .invoke(null, "service.adb.tcp.port", "5555");
                    } catch (Throwable ignored) {}
                    JSONObject js = new JSONObject();
                    js.put("ok", true);
                    js.put("adb_enabled", Settings.Global.getInt(
                            ctx.getContentResolver(), Settings.Global.ADB_ENABLED, 0));
                    // 诊断：把 service.adb.tcp.port 当前值也回显出来
                    String tcp = "";
                    try {
                        Class<?> sp = Class.forName("android.os.SystemProperties");
                        tcp = String.valueOf(sp.getMethod("get", String.class)
                                .invoke(null, "service.adb.tcp.port"));
                    } catch (Throwable ignored) {}
                    js.put("tcp_port", tcp);
                    sendJson(js.toString());
                } catch (Exception e) {
                    err = e.getMessage();
                    Log.w("CastList", "setadb failed: " + err);
                    sendJson("{\"ok\":false,\"msg\":" + JSONObject.quote(String.valueOf(err)) + "}");
                }

            } else if (path.equals("/downloads")) {
                // v24: 已下载页已合并进 /manage；保留 302 兼容旧书签与页面里的旧链接
                send("HTTP/1.1 302 Found\r\nLocation: /manage\r\nContent-Length: 0\r\n\r\n");

            } else if (path.equals("/webdav")) {
                // v23: WebDAV 打开下载目录说明页（只读模式 + 两种打开方式）
                send(page("WebDAV 打开下载目录", webdavPageHtml()), "text/html; charset=utf-8");

            } else if (path.equals("/favorites")) {
                send(page("收藏列表", favoritesHtml()), "text/html; charset=utf-8");

            } else if (path.equals("/status")) {
                send(page("设备状态", statusHtml()), "text/html; charset=utf-8");

            } else if (path.equals("/manage")) {
                send(page("管理", manageHtml()), "text/html; charset=utf-8");

            } else if (path.startsWith("/play/")) {
                servePlayPage(urlDecode(path.substring("/play/".length())));

            } else if (path.startsWith("/file/")) {
                serveFile(urlDecode(path.substring("/file/".length())), query);

            } else if (path.startsWith("/dav/")) {
                // v22: WebDAV 文件下载 —— /dav/xxx.mp4 复用 /file/ 的 Range 逻辑
                serveFile(urlDecode(path.substring("/dav/".length())), query);

            } else if (path.equals("/mobile.apk")) {
                // v33: 手机版 APK 下载 —— 优先用网页上传的覆盖包，否则用 assets 内置包
                serveMobileApk();

            } else if (path.equals("/qr.js")) {
                // v33: 二维码生成库（MIT，随 APK assets 分发），浏览器端按当前 host 动态生成
                serveAsset("qr.js", "application/javascript; charset=utf-8");

            } else if (path.equals("/api/resetmobile")) {
                // v33: 删掉网页上传的覆盖包，恢复使用 TV 版内置手机版 APK
                File ov = mobileOverride();
                boolean ok = !ov.exists() || ov.delete();
                sendJson("{\"ok\":" + ok + ",\"msg\":\"已恢复使用内置版\"}");

            } else if (path.equals("/favicon.ico")) {
                send("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n");

            } else {
                send(page("电视果投屏列表", listHtml()), "text/html; charset=utf-8");
            }
        }

        /**
         * v27: POST /api/installapk — 从电脑上传 APK 二进制流并安装。
         * 请求体是裸 APK 字节（Content-Type: application/octet-stream），
         * 文件名放 query 的 name 参数里。上传后写临时文件，交给 PackageInstaller 静默安装。
         */
        private void routePost(String path, String query, InputStream in) throws IOException {
            if (path.equals("/api/uploadmobile")) {
                // v33: 电脑端上传新版手机版 APK，覆盖内置包（不用重编 TV 版）
                handleUploadMobile(in);
                return;
            }
            if (!path.equals("/api/installapk")) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            String name = urlDecode(param(query, "name"));
            if (name.isEmpty()) name = "upload.apk";
            // 只取安全文件名，防路径穿越
            name = new File(name).getName();
            if (!name.toLowerCase(Locale.US).endsWith(".apk")) {
                sendJson("{\"ok\":false,\"msg\":\"只接受 .apk 文件\"}");
                return;
            }
            String cl = headers.get("content-length");
            long total = -1;
            try { if (cl != null) total = Long.parseLong(cl); } catch (Exception ignored) {}
            if (total <= 0 || total > 500L * 1024 * 1024) {
                sendJson("{\"ok\":false,\"msg\":\"文件大小无效或超过 500MB\"}");
                return;
            }
            // 上传到 cache 目录（不占下载目录、不触发空间清理）
            File tmpDir = new File(ctx.getCacheDir(), "apk_upload");
            if (!tmpDir.exists()) tmpDir.mkdirs();
            File tmp = new File(tmpDir, "upload.apk");
            socket.setSoTimeout(60000); // 上传大文件放宽读超时
            long remain = total;
            FileOutputStream fos = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            try {
                while (remain > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remain));
                    if (n < 0) break;
                    fos.write(buf, 0, n);
                    remain -= n;
                }
            } finally {
                fos.close();
            }
            if (tmp.length() != total) {
                tmp.delete();
                sendJson("{\"ok\":false,\"msg\":\"上传不完整，期望 " + total + " 实际 " + tmp.length() + "\"}");
                return;
            }
            lastInstallName = name;
            lastInstallStatus = "installing";
            // 交给 PackageInstaller，异步回调写 lastInstallStatus
            String err = installApk(tmp);
            if (err != null) {
                lastInstallStatus = "fail:" + err;
                sendJson("{\"ok\":false,\"msg\":" + JSONObject.quote(String.valueOf(err)) + "}");
                return;
            }
            JSONObject okJs = new JSONObject();
            try { okJs.put("ok", true); okJs.put("msg", "已上传，正在安装 " + name); } catch (Exception ignored) {}
            sendJson(okJs.toString());
        }

        /**
         * v33: 接收电脑上传的手机版 APK 裸字节，写到 getFilesDir()/mobile.apk。
         * 与 /api/installapk 的区别：只存为下载包，不调用 PackageInstaller 安装。
         * 之后 GET /mobile.apk 会优先返回这个文件；删掉它即恢复内置版。
         */
        private void handleUploadMobile(InputStream in) throws IOException {
            String cl = headers.get("content-length");
            long total = -1;
            try { if (cl != null) total = Long.parseLong(cl); } catch (Exception ignored) {}
            if (total <= 0 || total > 100L * 1024 * 1024) {
                sendJson("{\"ok\":false,\"msg\":\"文件大小无效或超过 100MB\"}");
                return;
            }
            File out = mobileOverride();
            File tmp = new File(ctx.getFilesDir(), "mobile.apk.tmp");
            socket.setSoTimeout(60000); // 上传放宽读超时
            FileOutputStream fos = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            long remain = total;
            try {
                while (remain > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remain));
                    if (n < 0) break;
                    fos.write(buf, 0, n);
                    remain -= n;
                }
            } finally {
                fos.close();
            }
            if (tmp.length() != total) {
                tmp.delete();
                sendJson("{\"ok\":false,\"msg\":\"上传不完整，期望 " + total + " 实际 " + tmp.length() + "\"}");
                return;
            }
            // 简单校验 ZIP/APK 文件头，防止误传非 APK 文件把下载包弄坏
            FileInputStream chk = new FileInputStream(tmp);
            byte[] magic = new byte[4];
            int got = chk.read(magic);
            chk.close();
            if (got < 4 || magic[0] != 'P' || magic[1] != 'K') {
                tmp.delete();
                sendJson("{\"ok\":false,\"msg\":\"不是有效的 APK（缺少 PK 文件头）\"}");
                return;
            }
            if (out.exists() && !out.delete()) {
                tmp.delete();
                sendJson("{\"ok\":false,\"msg\":\"无法删除旧覆盖包\"}");
                return;
            }
            if (!tmp.renameTo(out)) {
                tmp.delete();
                sendJson("{\"ok\":false,\"msg\":\"写入覆盖包失败\"}");
                return;
            }
            Log.i("CastList", "mobile APK overridden: " + total + " bytes");
            sendJson("{\"ok\":true,\"msg\":\"已更新手机版 APK（" + total + " 字节）\",\"size\":" + total + "}");
        }

        /**
         * 用 PackageInstaller 静默安装 APK（电视果已 appops allow REQUEST_INSTALL_PACKAGES）。
         * 同包名同签名覆盖安装可免确认；装其它包名会弹系统确认框（Android 安全限制，网页绕不过）。
         * 返回 null 表示已提交，返回字符串表示失败原因。
         */
        private String installApk(File apk) {
            try {
                PackageInstaller pm = ctx.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                // 注：setRequireUserAction / USER_ACTION_DUMMY 在部分 android.jar 版本不存在，
                // 为兼容编译环境这里不调用；同签名覆盖安装默认仍可免确认
                int sessionId = pm.createSession(params);
                PackageInstaller.Session session = pm.openSession(sessionId);
                OutputStream out = session.openWrite("base.apk", 0, apk.length());
                FileInputStream fin = new FileInputStream(apk);
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = fin.read(buf)) > 0) out.write(buf, 0, n);
                fin.close();
                session.fsync(out);
                out.close();

                Intent intent = new Intent(INSTALL_ACTION);
                intent.setPackage(ctx.getPackageName());
                // v27: 必须用 FLAG_MUTABLE —— 系统安装器要往这个 Intent 里回填
                // EXTRA_STATUS / EXTRA_STATUS_MESSAGE，用 IMMUTABLE 在当贝 ROM 上回填失败（extras=null）
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) {
                    flags |= PendingIntent.FLAG_MUTABLE;
                }
                PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, intent, flags);
                session.commit(pi.getIntentSender());
                session.close();
                Log.i("CastList", "APK install submitted: " + apk.length() + "B");
                return null;
            } catch (Exception e) {
                Log.w("CastList", "installApk: " + e.getMessage());
                return e.getMessage();
            }
        }

        /**
         * SSE（Server-Sent Events）订阅：建立长连接，只有数据指纹变化时才推送新 HTML 片段。
         * 浏览器用 EventSource 接收，仅替换列表容器，不再每 5 秒整页 reload。
         * 每 15 秒发一次心跳注释，防止中间设备断开空闲连接。
         */
        private void serveEvents() throws IOException {
            OutputStream os = socket.getOutputStream();
            os.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream; charset=utf-8\r\n"
                    + "Cache-Control: no-cache\r\n"
                    + "Connection: keep-alive\r\n"
                    + "X-Accel-Buffering: no\r\n\r\n").getBytes("UTF-8"));
            os.flush();

            String lastFp = "";
            int beat = 0;
            while (running && !socket.isClosed()) {
                String fp = dataFingerprint();
                if (!fp.equals(lastFp)) {
                    lastFp = fp;
                    String html = listBodyHtml(); // 只发可变内容（空间条+状态栏+表格），不含 <!DOCTYPE>
                    html = html.replace("\n", ""); // SSE data 必须是单行
                    os.write(("event: update\ndata: " + html + "\n\n").getBytes("UTF-8"));
                    os.flush();
                }
                beat++;
                if (beat % 15 == 0) { // 约 15 秒（循环 1 秒一次）发心跳
                    os.write(": keepalive\n\n".getBytes("UTF-8"));
                    os.flush();
                }
                try { Thread.sleep(1000); }
                catch (InterruptedException e) { break; }
            }
        }

        /** 数据指纹：v42 用 Store 版本号做 O(1) 变更检测（覆盖新增/去重/收藏/删除），
         *  不再每秒 store.all() 全量序列化 400+ 记录；其余字段与 v39 完全一致。 */
        private String dataFingerprint() {
            StringBuilder sb = new StringBuilder();
            sb.append("rev=").append(store.revision());
            for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
                sb.append(",j").append(e.getKey()).append("=").append(e.getValue().optString("status", ""));
            }
            sb.append(",f=").append(fileCount()).append(",free=").append(freeBytes());
            sb.append(",resume=").append(store.isResumeOnBoot()); // v16: 开关变化也触发 SSE 同步多标签页
            // v18: 收藏数量/标记变化也推一次，保证收藏按钮在各标签同步
            sb.append(",fav=").append(store.favoriteCount());
            // v18: 只把"重试中"这种低频状态变化纳入指纹（避免每秒网速变化都重绘主页 DOM）。
            //      实时进度/网速由设备状态页自己每 2 秒轮询 /api/list 获取，不依赖 SSE。
            for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
                sb.append(",r").append(e.getKey()).append("=")
                  .append(e.getValue().optBoolean("retrying", false));
            }
            return sb.toString();
        }

        /** 边下边放播放页：HTML5 video 走 /file/xxx?inline=1，支持拖动进度条（Range） */
        private void servePlayPage(String name) throws IOException {
            String enc = urlEncode(name);
            String body = "<h2>▶ " + esc(name) + "</h2>"
                    + "<video src=\"/file/" + enc + "?inline=1\" controls autoplay "
                    + "style=\"width:100%;max-width:860px;background:#000\"></video>"
                    + "<p style='margin-top:14px'><a href=\"/file/" + enc + "\">⬇ 下载到本地</a> · "
                    + "<a href=\"/manage\">← 管理 / 已下载</a></p>"
                    + "<p><small>浏览器边下边放；若无法播放（编码不兼容），请用 VLC/PotPlayer 打开 "
                    + "http://" + localIp() + ":" + PORT + "/file/" + enc + "</small></p>";
            // v41 安全：title 直接拼进 <title>，必须转义（name 来自 URL 路径，用户可控）
            send(page("播放 - " + esc(name), body), "text/html; charset=utf-8");
        }

        /** 提供已下载文件，支持 Range 断点续传（手机浏览器可播放/续传） */
        private void serveFile(String name, String query) throws IOException {
            File f = new File(dlDir, new File(name).getName()); // getName 防路径穿越
            if (!f.exists() || !f.isFile()) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            long size = f.length();
            long start = 0, end = size - 1;
            String range = headers.get("range"); // fillHeaders 里 key 已转小写
            int code = 200;
            if (range != null && range.startsWith("bytes=")) {
                try {
                    String[] seg = range.substring(6).split("-");
                    start = Long.parseLong(seg[0]);
                    if (seg.length > 1 && !seg[1].isEmpty()) end = Long.parseLong(seg[1]);
                    if (end >= size) end = size - 1;
                    code = 206;
                } catch (Exception e) { start = 0; end = size - 1; code = 200; }
            }
            long length = end - start + 1;
            // inline=1 时浏览器内联播放（/play/ 页用）；否则 attachment 触发下载
            String disp = "1".equals(param(query, "inline")) ? "inline" : "attachment";
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(code).append(code == 206 ? " Partial Content" : " OK").append("\r\n");
            head.append("Content-Type: video/mp4\r\n");
            head.append("Accept-Ranges: bytes\r\n");
            // v12: RFC5987 编码——ASCII 回退名 + UTF-8 percent 编码名，解决中文文件名乱码
            String asciiName = name.replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "_");
            String utf8Name = urlEncode(name).replace("+", "%20");
            head.append("Content-Disposition: ").append(disp)
                    .append("; filename=\"").append(asciiName).append("\"")
                    .append("; filename*=UTF-8''").append(utf8Name).append("\r\n");
            head.append("Content-Length: ").append(length).append("\r\n");
            if (code == 206) head.append("Content-Range: bytes ").append(start).append("-")
                    .append(end).append("/").append(size).append("\r\n");
            head.append("Connection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("UTF-8"));
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            raf.seek(start);
            byte[] buf = new byte[262144];
            long left = length;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                os.write(buf, 0, n);
                left -= n;
            }
            raf.close();
        }

        // ===== v41 安全：CSRF 防护 =====
        /** 状态变更接口清单（读接口不拦，避免影响 SSE / 下载直链 / WebDAV） */
        private boolean isWriteApi(String path) {
            return path.equals("/api/download") || path.equals("/api/delete")
                    || path.equals("/api/deletefull") || path.equals("/api/deletebatch")
                    || path.equals("/api/setresume") || path.equals("/api/favorite")
                    || path.equals("/api/favfile") || path.equals("/api/playontv")
                    || path.equals("/api/setadb") || path.equals("/api/installapk")
                    || path.equals("/api/uploadmobile") || path.equals("/api/resetmobile");
        }

        /**
         * 判断是否为跨站请求。规则：
         * - Sec-Fetch-Site: cross-site / same-site → 拦（现代浏览器）
         * - Origin 存在且与 Host 不一致 → 拦
         * - 两者都没有（手机 App / curl / 老浏览器 / DLNA）→ 放行，保持零配置兼容
         */
        private boolean csrfBlocked() {
            String site = headers.get("sec-fetch-site");
            if (site != null && ("cross-site".equalsIgnoreCase(site)
                    || "same-site".equalsIgnoreCase(site))) return true;
            String origin = headers.get("origin");
            String host = headers.get("host");
            if (origin != null && !origin.isEmpty() && host != null && !host.isEmpty()) {
                try {
                    String oh = new URL(origin).getHost().toLowerCase(Locale.US);
                    String hh = host.split(":")[0].toLowerCase(Locale.US);
                    if (!oh.equals(hh)) return true;
                } catch (Exception e) { return true; }
            }
            return false;
        }

        // 请求头缓存（仅 Range 需要）
        private final Map<String, String> headers = new HashMap<>();
        // 覆写 run 里填充 headers —— 见下方 fillHeaders 钩子
        private void fillHeaders(String rawLine) {
            int c = rawLine.indexOf(':');
            if (c > 0) headers.put(rawLine.substring(0, c).trim().toLowerCase(),
                    rawLine.substring(c + 1).trim());
        }

        // ===== 响应发送辅助 =====
        private void sendJson(String json) throws IOException {
            send(json, "application/json; charset=utf-8");
        }

        private void send(String body, String ctype) throws IOException {
            byte[] data = body.getBytes("UTF-8");
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 200 OK\r\n");
            head.append("Content-Type: ").append(ctype).append("\r\n");
            head.append("Content-Length: ").append(data.length).append("\r\n");
            head.append("Cache-Control: no-cache\r\n");
            head.append("Connection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("UTF-8"));
            os.write(data);
            os.flush();
        }

        private void send(String raw) throws IOException {
            socket.getOutputStream().write(raw.getBytes("UTF-8"));
            socket.getOutputStream().flush();
        }

        // ===== v33: 手机版 APK 二维码下载 =====
        /** 二进制响应（APK / 静态资源）：body 不做 UTF-8 转换，避免损坏 ZIP 字节 */
        private void sendBytes(byte[] data, String ctype, String extra) throws IOException {
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 200 OK\r\n");
            head.append("Content-Type: ").append(ctype).append("\r\n");
            head.append("Content-Length: ").append(data.length).append("\r\n");
            head.append("Cache-Control: no-cache\r\n");
            if (extra != null) head.append(extra);
            head.append("Connection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("UTF-8"));
            os.write(data);
            os.flush();
        }

        /** 读 assets 下的原始字节 */
        private byte[] readAsset(String name) {
            try {
                InputStream is = ctx.getAssets().open(name);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = is.read(b)) > 0) bos.write(b, 0, n);
                is.close();
                return bos.toByteArray();
            } catch (Exception e) {
                Log.w("CastList", "readAsset " + name + ": " + e.getMessage());
                return null;
            }
        }

        /** 读外置覆盖文件的原始字节 */
        private byte[] readAll(File f) {
            try {
                FileInputStream fis = new FileInputStream(f);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = fis.read(b)) > 0) bos.write(b, 0, n);
                fis.close();
                return bos.toByteArray();
            } catch (Exception e) {
                return null;
            }
        }

        /** 网页上传的覆盖包路径（存在时优先于 assets 内置版） */
        private File mobileOverride() {
            return new File(ctx.getFilesDir(), "mobile.apk");
        }

        /** GET /mobile.apk：优先外置覆盖，其次 assets 内置 */
        private void serveMobileApk() throws IOException {
            File ov = mobileOverride();
            byte[] data = (ov.isFile() && ov.length() > 0) ? readAll(ov) : readAsset("mobile.apk");
            if (data == null || data.length == 0) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            sendBytes(data, "application/vnd.android.package-archive",
                    "Content-Disposition: attachment; filename=\"tvguo-castlist-mobile.apk\"\r\n");
        }

        /** GET /qr.js：返回 assets 里的静态 JS */
        private void serveAsset(String name, String ctype) throws IOException {
            byte[] data = readAsset(name);
            if (data == null) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            sendBytes(data, ctype, null);
        }

        // ===== v22: WebDAV 最小实现（供 Windows 资源管理器映射网络驱动器）=====
        /** WebDAV XML 里的文本转义 */
        private String xmlEsc(String s) {
            if (s == null) return "";
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    .replace("\"", "&quot;").replace("'", "&apos;");
        }

        /** 发一个带自定义状态码/头的响应体 */
        private void sendRaw(int code, String reason, String ctype, String extraHead, byte[] body)
                throws IOException {
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
            head.append("Content-Type: ").append(ctype).append("\r\n");
            if (extraHead != null && !extraHead.isEmpty()) head.append(extraHead);
            head.append("Content-Length: ").append(body.length).append("\r\n");
            head.append("Cache-Control: no-cache\r\n");
            head.append("Connection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("UTF-8"));
            os.write(body);
            os.flush();
        }

        /**
         * WebDAV 路由：Windows 资源管理器映射 \\IP@18090\DavWWWRoot 时，
         * 会先发 OPTIONS 探测能力，再对 "/" 发 PROPFIND（Depth: 1）列目录。
         * 这里只暴露 downloads 一个目录，映射到 WebDAV 根 "/"，只读浏览 + 下载。
         */
        private void routeWebDav(String method, String path) throws IOException {
            // WebDAV 根挂到 /dav 和 / 都可以；这里统一把 /dav 前缀剥掉
            if (path.startsWith("/dav")) path = path.substring(4);
            if (path.isEmpty()) path = "/";

            if ("OPTIONS".equals(method)) {
                sendRaw(200, "OK", "text/plain",
                        "DAV: 1,2\r\nAllow: OPTIONS, PROPFIND, GET, HEAD\r\n", new byte[0]);
                return;
            }

            // PROPFIND：列出根目录（downloads）下的文件
            String depth = headers.get("depth");
            if (depth == null || depth.isEmpty()) depth = "1";
            int dep = "0".equals(depth) ? 0 : 1; // 只支持 0/1，无穷大降级为 1

            // 构造 href 前缀：Windows 访问 \\IP@18090\DavWWWRoot，PROPFIND 目标是 "/"
            String host = headers.get("host");
            if (host == null || host.isEmpty()) host = localIp() + ":" + PORT;
            String base = "http://" + host + "/dav";

            StringBuilder xml = new StringBuilder();
            xml.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
               .append("<D:multistatus xmlns:D=\"DAV:\">");

            // 根目录条目
            xml.append("<D:response><D:href>").append(xmlEsc(base + "/"))
               .append("</D:href><D:propstat><D:prop>")
               .append("<D:displayname>downloads</D:displayname>")
               .append("<D:resourcetype><D:collection/></D:resourcetype>")
               .append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>");

            if (dep >= 1) {
                File[] fs = dlDir.listFiles();
                List<File> list = new ArrayList<File>();
                if (fs != null) for (File f : fs) if (f.isFile()) list.add(f);
                Collections.sort(list, new Comparator<File>() {
                    public int compare(File a, File b) { return a.getName().compareToIgnoreCase(b.getName()); }
                });
                for (File f : list) {
                    String enc = urlEncode(f.getName());
                    xml.append("<D:response><D:href>").append(xmlEsc(base + "/" + enc))
                       .append("</D:href><D:propstat><D:prop>")
                       .append("<D:displayname>").append(xmlEsc(f.getName())).append("</D:displayname>")
                       .append("<D:resourcetype/>")
                       .append("<D:getcontentlength>").append(f.length()).append("</D:getcontentlength>")
                       .append("<D:getlastmodified>").append(httpDate(f.lastModified())).append("</D:getlastmodified>")
                       .append("<D:getcontenttype>video/mp4</D:getcontenttype>")
                       .append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>");
                }
            }
            xml.append("</D:multistatus>");
            sendRaw(207, "Multi-Status", "application/xml; charset=utf-8", "",
                    xml.toString().getBytes("UTF-8"));
        }

        /** HTTP 日期格式（WebDAV getlastmodified 用）—— 静态实例在外层类，此处仅包装 */
        private String httpDate(long ms) {
            synchronized (HTTP_DATE_FMT) {
                return HTTP_DATE_FMT.format(new java.util.Date(ms));
            }
        }

        // ===== 页面生成 =====
        private String page(String title, String body) {
            return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                    + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                    + "<title>" + title + "</title><style>"
                    + "body{font-family:-apple-system,'Microsoft YaHei',sans-serif;max-width:900px;"
                    + "margin:24px auto;padding:0 16px;color:#222}"
                    + "h1{font-size:22px}table{width:100%;border-collapse:collapse;font-size:14px}"
                    + "th,td{padding:9px 8px;border-bottom:1px solid #e5e5e5;text-align:left;vertical-align:top}"
                    + "th{background:#fafafa}.btn{background:#1677ff;color:#fff;border:0;padding:5px 12px;"
                    + "border-radius:5px;cursor:pointer;font-size:13px;text-decoration:none;display:inline-block}"
                    + ".btn.tv{background:#722ed1}.btn.del{background:#ff4d4f}.st{font-size:12px;color:#666}.ok{color:#0a0}a{color:#1677ff}"
                    + ".bar{background:#f0f7ff;padding:10px 14px;border-radius:8px;margin-bottom:16px;font-size:13px}"
                    + ".hero{background:linear-gradient(135deg,#1677ff,#4096ff);color:#fff;padding:16px 18px;"
                    + "border-radius:10px;margin-bottom:16px}"
                    + ".hero .host{font-size:24px;font-weight:700;letter-spacing:.5px;word-break:break-all}"
                    + ".hero .host a{color:#fff;text-decoration:none;border-bottom:1px dashed rgba(255,255,255,.7)}"
                    + ".hero .real{margin-top:6px;font-size:12px;opacity:.92;word-break:break-all}"
                    + ".bar2{background:#fff;border:1px solid #e5e5e5;border-radius:8px;padding:12px 14px;"
                    + "margin-bottom:16px;font-size:13px}"
                    + ".track{height:8px;background:#eef2f7;border-radius:4px;margin:8px 0 4px;overflow:hidden}"
                    + ".fill{height:100%;background:#1677ff;border-radius:4px}"
                    // v18: 顶部导航条 + 收藏星标 + 状态页样式
                    + ".nav{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:16px;"
                    + "border-bottom:1px solid #e5e5e5;padding-bottom:10px}"
                    + ".nav a{padding:6px 14px;border-radius:6px;text-decoration:none;"
                    + "background:#f5f5f5;color:#444;font-size:14px}"
                    + ".nav a.on{background:#1677ff;color:#fff;font-weight:600}"
                    // v42: 版本徽标（醒目紫底白字，贴在导航条右侧，一眼确认当前运行版本）
                    + ".ver{margin-left:auto;background:#722ed1;color:#fff;padding:6px 12px;"
                    + "border-radius:6px;font-size:13px;font-weight:700;white-space:nowrap}"
                    + ".btn.fav{background:#faad14}.btn.fav.on{background:#fa8c16}"
                    + ".pill{display:inline-block;padding:2px 8px;border-radius:10px;"
                    + "font-size:12px;background:#f0f0f0;color:#666}"
                    + ".pill.dl{background:#e6f4ff;color:#1677ff}.pill.err{background:#fff1f0;color:#ff4d4f}"
                    + ".pill.fav{background:#fff7e6;color:#d46b08}"
                    + ".grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));"
                    + "gap:12px;margin-bottom:16px}"
                    + ".card{background:#fafafa;border:1px solid #e5e5e5;border-radius:8px;padding:12px 14px}"
                    + ".card .k{font-size:12px;color:#888}.card .v{font-size:20px;font-weight:700;margin-top:4px}"
                    + ".toolbar{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin-bottom:12px}"
                    + ".toolbar a{padding:5px 12px;background:#f5f5f5;border-radius:5px;text-decoration:none;font-size:13px}"
                    + ".toolbar a.on{background:#1677ff;color:#fff}"
                    + "input[type=checkbox]{cursor:pointer;width:15px;height:15px}"
                    + "</style></head><body>"
                    + "<div class=\"nav\" id=\"nav\">"
                    + "<a href=\"/\" data-p=\"/\">📺 播放列表</a>"
                    + "<a href=\"/favorites\" data-p=\"/favorites\">⭐ 收藏列表</a>"
                    + "<a href=\"/status\" data-p=\"/status\">📊 设备状态</a>"
                    // v24: 合并「管理 + 已下载」为一页，导航去掉重复的 📁 已下载
                    + "<a href=\"/manage\" data-p=\"/manage\">🔧 管理 / 已下载</a>"
                    + "<a href=\"/webdav\" target=\"_blank\" data-p=\"/webdav\" title=\"用 WebDAV 在电脑上打开下载目录（只读）\">📂 打开下载目录</a>"
                    + "<span class=\"ver\" title=\"内部构建号（非对外版本号），对外版本见安装包 Manifest\">build 48</span>"
                    + "</div>"
                    + "<script>(function(){var p=location.pathname;"
                    + "var as=document.getElementById('nav').getElementsByTagName('a');"
                    + "for(var i=0;i<as.length;i++){if(as[i].getAttribute('data-p')===p)as[i].className='on';}"
                    + "})();</script>"
                    + body
                    // v10: 电视播放按钮通用脚本（列表页 + 下载页共用）
                    + "<script>"
                    + "function tvPlay(a){"
                    + "var old=a.innerHTML;a.innerHTML='⏳ 发送中…';"
                    + "fetch(a.href).then(function(r){return r.json()}).then(function(j){"
                    + "a.innerHTML=j.ok?'✓ 已发送到电视':'✗ '+j.msg;"
                    + "setTimeout(function(){a.innerHTML=old},3000);"
                    + "}).catch(function(){a.innerHTML='✗ 请求失败';"
                    + "setTimeout(function(){a.innerHTML=old},3000)});"
                    + "return false;};"
                    // v15: 删除已下载文件（异步 fetch，弹确认，不跳 JSON 页）
                    // 主页 '/'：靠 SSE 指纹变化自动刷新按钮为“下载”，无需整页刷新
                    // v24: /manage 页用自己的 mgrDel() 局部刷新（保留排序/勾选状态）；
                    //      这里保留通用兜底，旧 /downloads 书签已 302 到 /manage
                    + "function delFile(a){"
                    + "if(!confirm('删除此文件?'))return false;"
                    + "fetch(a.href).then(function(r){return r.json()}).then(function(j){"
                    + "a.innerHTML=j.ok?'✓ 已删除':'✗ 失败';"
                    + "if(j.ok&&location.pathname==='/manage'){setTimeout(function(){location.reload()},600);}"
                    + "else{setTimeout(function(){a.innerHTML='✕ 删除'},3000);}"
                    + "}).catch(function(){a.innerHTML='✗ 请求失败';"
                    + "setTimeout(function(){a.innerHTML='✕ 删除'},3000)});"
                    + "return false;};"
                    // v30: 完整删除（主页列表）—— 同时删文件 + 播放历史记录，成功后整页刷新
                    + "function delFull(a){"
                    + "if(!confirm('删除此视频? 下载文件和播放历史都会删除，不可恢复'))return false;"
                    + "fetch(a.href).then(function(r){return r.json()}).then(function(j){"
                    + "a.innerHTML=j.ok?'✓ 已删除':'✗ 失败';"
                    + "if(j.ok){setTimeout(function(){location.reload()},600);}"
                    + "else{setTimeout(function(){a.innerHTML='✕ 删除'},3000);}"
                    + "}).catch(function(){a.innerHTML='✗ 请求失败';"
                    + "setTimeout(function(){a.innerHTML='✕ 删除'},3000)});"
                    + "return false;};"
                    // v16: 开机自动重播开关——异步写设置，失败回滚复选框；SSE 会用服务端值覆盖以同步多标签页
                    + "function setResume(cb){"
                    + "var was=cb.checked;"
                    + "fetch('/api/setresume?on='+(was?1:0)).then(function(r){return r.json()}).then(function(j){"
                    + "if(!j.ok){cb.checked=!was;}"
                    + "}).catch(function(){cb.checked=!was;});"
                    + "};"
                    // v18: 收藏切换——成功后靠 SSE 指纹变化刷新按钮，不整页刷新
                    + "function favToggle(a){"
                    + "fetch(a.href).then(function(r){return r.json()}).then(function(j){"
                    + "if(!j.ok){a.innerHTML='✗ 失败';setTimeout(function(){location.reload()},800);}"
                    // v25: 收藏页切换成功后立即刷新列表与计数，不必等 SSE；主页无 loadFav 则跳过
                    + "else if(typeof loadFav==='function'){loadFav();}"
                    + "}).catch(function(){location.reload();});"
                    + "return false;};"
                    + "</script>"
                    + "</body></html>";
        }

        /** 首屏 HTML：顶部一个合并提示块 + 可变内容 + 尾部二维码卡片 + 页脚 + EventSource 客户端脚本 */
        private String listHtml() {
            // v48: 三条提示（手机版 / 打开面板bat / WebDAV）合并成一个 bar 块，放在导航栏下方。
            //      提示与二维码卡片都在 #dyn 之外，不会被 SSE 重绘覆盖；锚点可跳到尾部二维码。
            return mobileHintHtml()
                    + listBodyHtml()
                    + mobileCardHtml()
                    + "<p id=\"foot\"><small>服务运行在电视果本机 · 下载文件保存在 " + esc(dlDir.getAbsolutePath())
                    + " · 订阅模式：数据变化自动更新，页面不刷新</small></p>"
                    + "<script>"
                    + "var es=new EventSource('/api/events');"
                    + "es.addEventListener('update',function(e){"
                    + "var box=document.getElementById('dyn');if(box)box.innerHTML=e.data;"
                    + "});"
                    + "</script>";
        }

        /**
         * v48: 顶部合并提示块——手机版 / 打开面板bat / WebDAV 三条提示收进同一个 bar。
         * 在 #dyn 之外，不会被 SSE 重绘覆盖；锚点可跳到页面尾部二维码卡片。
         */
        private String mobileHintHtml() {
            return "<div class=\"bar\" style=\"margin-bottom:16px;line-height:1.9\">"
                    + "📱 需要手机版 App？<a href=\"#mobileQrCard\">扫描本页尾部二维码下载手机端 ↓</a>"
                    + "　<span class=\"st\">（与电视果连同一 WiFi，打开自动探测播放历史）</span><br>"
                    + "📁 在电脑上运行项目根目录的「打开电视果面板.bat」，自动探测电视果 IP 并打开本页。"
                    + "IP 由路由器分配经常变化，不用手动记地址。<br>"
                    + "📁 需要在电脑上浏览下载目录？<a href=\"/webdav\" target=\"_blank\">打开 WebDAV 使用说明（只读）→</a>"
                    + "　<span class=\"st\">（资源管理器地址 / 首次配置 / 大文件复制说明都在该页）</span></div>";
        }

        /**
         * v33: 主页「手机版 App」二维码卡片；v35 移到页面尾部（播放列表表格之后、页脚之前）。
         * 关键：必须放在 #dyn 之外 —— dyn 会被 SSE 每次数据变化时整体重绘，
         * 放里面二维码 div 会被覆盖、script 会反复执行。
         * 二维码内容用 location.origin 动态拼，电视果 IP（DHCP）变了会自动跟随。
         */
        private String mobileCardHtml() {
            return "<div id=\"mobileQrCard\" class=\"bar2\" style=\"background:#f6ffed;border-color:#b7eb8f;"
                    + "display:flex;gap:16px;align-items:flex-start;flex-wrap:wrap\">"
                    + "<div id=\"mobileQr\" style=\"flex:0 0 148px;width:148px;height:148px;"
                    + "background:#fff;padding:6px;border:1px solid #e5e5e5;border-radius:6px\"></div>"
                    + "<div style=\"flex:1 1 280px;min-width:240px\">"
                    + "<b>📱 手机版 App（与电视果同一 WiFi 即可用）</b>"
                    + "<div style=\"margin-top:6px;line-height:1.9\">"
                    + "用手机<b>相机 / 浏览器</b>扫左侧二维码下载安装；或在手机浏览器打开 "
                    + "<a href=\"/mobile.apk\">⬇ 直接下载手机版 APK</a>。<br>"
                    + "微信 / 支付宝内置浏览器会拦截 APK 下载，请用系统相机或 Chrome 扫码；"
                    + "安装时需允许「未知来源应用」。<br>"
                    + "装好后打开 App，会自动探测同网段电视果并显示播放历史。"
                    + "</div>"
                    + "<div class=\"st\" style=\"margin-top:8px;word-break:break-all\">"
                    + "二维码内容：<code id=\"mobileQrUrl\" style=\"user-select:all;background:#fff;"
                    + "padding:2px 6px;border-radius:3px\">"
                    + esc("http://" + localIp() + ":" + PORT + "/mobile.apk") + "</code></div>"
                    + "</div></div>"
                    + "<script src=\"/qr.js\"></script>"
                    + "<script>"
                    + "(function(){"
                    + "var url=location.origin+'/mobile.apk';"
                    + "var u=document.getElementById('mobileQrUrl');if(u)u.textContent=url;"
                    + "var box=document.getElementById('mobileQr');"
                    + "try{"
                    + "var qr=qrcode(0,'M');qr.addData(url);qr.make();"
                    + "var n=qr.getModuleCount(),pad=4,total=n+pad*2;"
                    + "var s='<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"100%\" height=\"100%\""
                    + " viewBox=\"0 0 '+total+' '+total+'\" shape-rendering=\"crispEdges\">';"
                    + "s+='<rect width=\"'+total+'\" height=\"'+total+'\" fill=\"#fff\"/>';"
                    + "for(var r=0;r<n;r++){for(var c=0;c<n;c++){if(qr.isDark(r,c)){"
                    + "s+='<rect x=\"'+(c+pad)+'\" y=\"'+(r+pad)+'\" width=\"1\" height=\"1\" fill=\"#000\"/>';"
                    + "}}}"
                    + "s+='</svg>';box.innerHTML=s;"
                    + "}catch(e){box.textContent='二维码生成失败：'+e.message;}"
                    + "})();"
                    + "</script>";
        }

        /** 可变内容（空间条 + 状态栏 + 表格）——首屏与 SSE 推送共用，ID 用 dyn 包住；v48 起不含静态提示 */
        private String listBodyHtml() {
            JSONArray arr = store.all();
            StringBuilder rows = new StringBuilder();
            for (int i = arr.length() - 1; i >= 0; i--) {
                JSONObject r = arr.optJSONObject(i);
                if (r == null) continue;
                String id = String.valueOf(r.optInt("id"));
                // 保留原始标题：按钮状态要靠它反查磁盘文件（jobs 是内存态，服务重启后清空）
                String rawTitle = r.optString("title", "video");
                String title = esc(rawTitle);
                if (title.isEmpty()) title = "(无标题)";
                String site = esc(r.optString("site_id", ""));
                String date = esc(r.optString("record_date", ""));
                String dur = esc(r.optString("duration", ""));
                JSONObject job = jobs.get(id);
                String btn = "下载按钮占位";
                String st = job == null ? "" : job.optString("status", "");
                // 服务重启后 jobs 清空，但文件仍在磁盘：按下载时的同名规则反查
                File saved = new File(dlDir, safeFilename(rawTitle) + ".mp4");
                boolean hasFile = saved.isFile() && saved.length() > 0;
                if ("downloading".equals(st)) {
                    btn = "<span class=\"st\">⏬ 自动下载中…</span>";
                } else if ("done".equals(st) || hasFile) {
                    // 优先用 job 里的文件名，重启后用磁盘反查的文件名
                    String fn = "done".equals(st) ? job.optString("file", "") : saved.getName();
                    long size = "done".equals(st) ? job.optLong("size") : saved.length();
                    btn = "<a class=\"btn\" href=\"/play/" + urlEncode(fn) + "\">▶ 电脑播放</a> "
                            + "<a class=\"btn tv\" href=\"/api/playontv?name=" + urlEncode(fn)
                            + "\" onclick=\"return tvPlay(this)\">📺 电视播放</a> "
                            + "<a class=\"btn\" href=\"/file/" + urlEncode(fn) + "\">⬇ 下载</a> "
                            // v30: 主页删除 = 下载文件 + 播放历史一起删（与手机版行为一致）
                            + "<a class=\"btn del\" href=\"/api/deletefull?id=" + id
                            + "\" onclick=\"return delFull(this)\">✕ 删除</a> "
                            + "<span class=\"st ok\">✓ " + fmtSize(size) + "</span>";
                } else if ("error".equals(st)) {
                    btn = "<a class=\"btn\" href=\"/api/download?id=" + id + "\">重试</a>"
                            + "<div class=\"st\">" + esc(job.optString("msg", "")) + "</div>";
                } else {
                    btn = "<a class=\"btn\" href=\"/api/download?id=" + id + "\">下载</a>";
                }
                // v18: 收藏按钮（已收藏=实心星+高亮），点击异步切换，SSE 自动刷新
                boolean faved = r.optBoolean("favorite", false);
                String favBtn = "<a class=\"btn fav" + (faved ? " on" : "") + "\" "
                        + "href=\"/api/favorite?id=" + id + "&on=" + (faved ? 0 : 1)
                        + "\" onclick=\"return favToggle(this)\" title=\"收藏后空间不足时最后删除\">"
                        + (faved ? "★ 已收藏" : "☆ 收藏") + "</a> ";
                rows.append("<tr><td>").append(id).append("</td><td>").append(title)
                        .append("</td><td>").append(site).append("</td><td>").append(date)
                        .append("</td><td>").append(dur).append("</td><td>").append(favBtn).append(btn)
                        .append("</td></tr>");
            }
            String table = rows.length() > 0
                    ? "<table><tr><th>#</th><th>标题</th><th>站点</th><th>投屏时间</th><th>时长</th><th>操作</th></tr>"
                    + rows + "</table>"
                    : "<p>(列表为空 — 用手机向电视果投屏后，10 秒内自动出现并自动下载)</p>";
            // v48: 三条静态提示已上移到 listHtml() 的合并提示块（#dyn 之外），此处不再重复渲染。
            // 存储空间条：总容量 / 已用 / 剩余 / 已下载占用 + 进度条
            long total = totalBytes(), used = usedBytes(), free = freeBytes(), dl = downloadBytes();
            int pct = (total > 0 && used >= 0) ? (int) (used * 100 / total) : 0;
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
            String space = "<div class=\"bar2\"><b>存储空间</b>　总容量 " + fmtSize(total)
                    + " · 已用 " + fmtSize(used) + " · 剩余 " + fmtSize(free)
                    + " · 已下载占用 " + fmtSize(dl) + "（" + fileCount() + " 个文件）"
                    + "<div class=\"track\"><div class=\"fill\" style=\"width:" + pct + "%\"></div></div>"
                    + "<div class=\"st\">已用 " + pct + "% · 总容量为电视果整机存储，下载与系统共用"
                    + " · 空间不足时自动删除最旧文件</div></div>";

            // v16: 开机重播开关（默认开）。关闭后电视果重启只启动服务，不会自动把上次视频投回电视
            boolean resumeOn = store.isResumeOnBoot();
            String switchHtml = "<label title=\"关闭后：重启电视果只启动服务，不自动播放上次视频\" "
                    + "style=\"cursor:pointer;user-select:none;white-space:nowrap\">"
                    + "<input type=\"checkbox\" id=\"resumeOnBoot\" onchange=\"setResume(this)\""
                    + (resumeOn ? " checked" : "") + "> 重启后自动播放上次视频</label>";
            // v48: WebDAV 提示已并入顶部合并提示块；详情仍在 /webdav 页，用相对路径自动跟随当前 host。
            String bar = "<div class=\"bar\">共 " + store.size() + " 条 · 已收藏 <b>" + store.favoriteCount()
                    + "</b> 条 · 订阅模式（数据变化自动更新，页面不刷新）· 投屏即自动下载 · "
                    + "<a href=\"/favorites\">收藏列表</a> · "
                    + "<a href=\"/status\">设备状态</a> · "
                    + "<a href=\"/manage\">管理</a> · "
                    + "<a href=\"/api/export\">导出JSON</a> · "
                    + "直链有时效，太旧需重新投屏<br>" + switchHtml + "</div>";
            // v48: 只发可变内容（空间条 + 状态栏 + 表格）；三条静态提示在 #dyn 之外的合并提示块里
            return "<div id=\"dyn\">" + space + bar + table + "</div>";
        }

        /** v23: WebDAV 说明页——在电脑上打开下载目录，明确「只读模式」和两种打开方式的区别 */
        private String webdavPageHtml() {
            String ip = localIp();
            String unc = "\\\\" + ip + "@18090\\DavWWWRoot";
            String url = "http://" + ip + ":" + PORT + "/dav/";
            String codeStyle = "user-select:all;display:inline-block;padding:8px 12px;background:#fff;"
                    + "border:1px solid #d9d9d9;border-radius:4px;font-size:16px";
            String btnStyle = "padding:6px 14px;border:1px solid #1677ff;background:#1677ff;color:#fff;"
                    + "border-radius:4px;cursor:pointer;font-size:13px";

            StringBuilder sb = new StringBuilder();
            // v26: 两条提示统一放到页面最上方（原来「首次使用」压在页面底部，容易漏看）
            // 醒目只读提示
            sb.append("<div class=\"bar2\" style=\"background:#fff1f0;border-color:#ffa39e\">")
              .append("<b style=\"color:#cf1322\">🔒 只读模式</b>：WebDAV 只能浏览文件、把文件拖到电脑，")
              .append("不能改名、删除或覆盖电视果上的文件。")
              .append("需要删除请到「<a href=\"/manage\">管理 / 已下载</a>」页。</div>");
            // 首次配置提示（与只读提示并列置顶）
            sb.append("<div class=\"bar2\" style=\"background:#fffbe6;border-color:#ffe58f\">")
              .append("<b>首次使用</b>：以管理员身份运行一次 <b>开启WebDAV.bat</b>")
              .append("（启动 WebClient 服务 + 允许 HTTP 基本认证 + 解除大文件复制限制），之后直接打开即可。")
              .append("WebDAV 服务端已在本 APK 内启用，端口 ").append(PORT).append("。</div>");
            // v32: Windows 自带 WebDAV 客户端(WebClient)默认有 50MB 上限，复制大文件会误报
            //      「文件访问被拒绝 / 需要管理员权限」。这里说明真实原因 + 彻底解决 + 绕行办法。
            sb.append("<div class=\"bar2\" style=\"background:#e6f4ff;border-color:#91caff\">")
              .append("<b style=\"color:#0958d9\">💾 复制大文件提示</b>：Windows 自带 WebDAV 挂载默认只能复制 ")
              .append("<b>小于 50 MB</b> 的文件；更大的文件会弹「文件访问被拒绝 / 需要管理员权限」。")
              .append("这是 <b>WebClient 的 50MB 上限</b>造成的误导文案，与只读模式、管理员权限都无关。<br>")
              .append("· <b>彻底解决</b>：以管理员身份运行一次 <b>开启WebDAV.bat</b>（已含解除 50MB 限制），")
              .append("重开资源管理器窗口即可，之后最大约 4GB 的文件都能拖出来。<br>")
              .append("· <b>不想改系统</b>：用「<a href=\"/manage\">管理 / 已下载</a>」页的下载按钮，")
              .append("或在浏览器打开 <code style=\"user-select:all\">http://")
              .append(esc(ip)).append(":").append(PORT).append("/file/</code> 后接视频文件名，")
              .append("也可用第三方 WebDAV 客户端（RaiDrive / Cyberduck），都不受此限制。</div>");
            sb.append("<h2>📂 在电脑上打开下载目录（WebDAV）</h2>");
            sb.append("<div class=\"bar2\">电视果上的实际目录：<code style=\"user-select:all\">")
              .append(esc(dlDir.getAbsolutePath())).append("</code></div>");

            // 方式一：地址栏临时打开
            sb.append("<h3>方式一 · 地址栏直接打开（临时浏览，推荐）</h3>")
              .append("<div class=\"bar2\">资源管理器地址栏粘贴下面地址，回车：<br>")
              .append("<code id=\"davUnc\" style=\"").append(codeStyle).append("\">")
              .append(esc(unc)).append("</code> ")
              .append("<button style=\"").append(btnStyle)
              .append("\" onclick=\"cpDav('davUnc')\">复制地址</button><br>")
              .append("<span class=\"st\">不占盘符，关掉窗口就断开，适合偶尔看看。</span></div>");

            // 方式二：映射网络驱动器
            sb.append("<h3>方式二 · 映射网络驱动器（长期当本地盘用）</h3>")
              .append("<div class=\"bar2\">资源管理器 → 此电脑 → 映射网络驱动器 → 文件夹填：<br>")
              .append("<code id=\"davUrl\" style=\"").append(codeStyle).append("\">")
              .append(esc(url)).append("</code> ")
              .append("<button style=\"").append(btnStyle)
              .append("\" onclick=\"cpDav('davUrl')\">复制地址</button><br>")
              .append("<span class=\"st\">分配一个盘符（如 Z:），可勾选「登录时重新连接」，开机自动连上。"
                    + "两种方式底层都是 WebDAV，只读规则相同。</span></div>");

            // 一键复制（http 页面下 navigator.clipboard 不可用，用 execCommand 兼容）
            sb.append("<script>function cpDav(id){"
                    + "var t=document.getElementById(id).textContent;"
                    + "var ta=document.createElement('textarea');ta.value=t;"
                    + "ta.style.position='fixed';ta.style.opacity='0';"
                    + "document.body.appendChild(ta);ta.select();"
                    + "var ok=false;try{ok=document.execCommand('copy')}catch(e){}"
                    + "document.body.removeChild(ta);"
                    + "alert(ok?('已复制: '+t):'自动复制失败, 请手动选中地址按 Ctrl+C');"
                    + "}</script>");
            return sb.toString();
        }

        // v24: 原 downloadsHtml() 已删除——「已下载」页整体合并进 manageHtml()：
        //      大文件名 / ⬇ 下载到电脑 / 完整目录路径 / 收藏切换 / SSE 自动刷新全部迁移过去。
        //      /downloads 路由改为 302 重定向到 /manage，旧书签和旧链接仍可用。

        /**
         * v18: 收藏列表页。数据来自 /api/favorites，支持按收藏时间 / 文件名排序。
         * 收藏文件在空间不足时"最后删除"（ensureSpace 两级策略）。
         */
        private String favoritesHtml() {
            StringBuilder sb = new StringBuilder();
            // v25: 计数 span 加 id，由 loadFav() 按接口返回的实时条数刷新。
            //      原先只在服务端渲染一次，取消收藏后条目会消失但这里数字不变。
            sb.append("<h2>⭐ 收藏列表 <span class=\"pill fav\" id=\"favCount\">")
              .append(store.favoriteCount()).append(" 条</span></h2>");
            sb.append("<div class=\"bar2\">收藏的视频在空间不足时<b>最后才删</b>：系统先清理未收藏的旧文件，"
                    + "全删完仍不够才会动收藏。收藏状态断电/重装都保留。</div>");
            // v45: 与管理页一致的方向切换——默认 收藏时间倒序↓ / 文件名正序↑，再点当前项反转
            sb.append("<div class=\"toolbar\">排序："
                    + "<a href=\"#\" class=\"on\" onclick=\"return favSort(this)\" data-s=\"favdate\" "
                    + "title=\"再点一次切换正序/倒序\">按收藏时间 <span class=\"sdir\">↓</span></a>"
                    + "<a href=\"#\" onclick=\"return favSort(this)\" data-s=\"name\" "
                    + "title=\"再点一次切换正序/倒序\">按文件名 <span class=\"sdir\">↑</span></a>"
                    + "</div><div id=\"favList\">加载中…</div>");
            sb.append("<script>"
                    + "function esc(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;')"
                    + ".replace(/>/g,'&gt;').replace(/\"/g,'&quot;');}"
                    + "function fmt(b){if(b<1048576)return b+'B';if(b<1073741824)return (b/1048576).toFixed(1)+'MB';"
                    + "return (b/1073741824).toFixed(2)+'GB';}"
                    // v25: 未下载的收藏条目点「⬇ 下载」触发后台下载任务；异步 fetch，不跳 JSON 页
                    + "function dlFav(a){"
                    + "fetch(a.href).then(function(r){return r.json()}).then(function(j){"
                    + "a.innerHTML=j.ok?'✓ 已开始下载':'✗ '+(j.msg||'失败');"
                    + "setTimeout(loadFav,1200);"
                    + "}).catch(function(){a.innerHTML='✗ 失败';});return false;}"
                    // v45: 与管理页一致——默认 收藏时间倒序↓ / 文件名正序↑，再点当前项切换方向
                    + "var favSortBy='favdate',favDesc={favdate:true,name:false};"
                    + "function favSort(a){var s=a.getAttribute('data-s');"
                    + "if(s===favSortBy)favDesc[s]=!favDesc[s];else favSortBy=s;"
                    + "loadFav();"
                    + "var ls=document.querySelectorAll('.toolbar a[data-s]');for(var i=0;i<ls.length;i++){"
                    + "var k=ls[i].getAttribute('data-s');ls[i].className=(k===favSortBy)?'on':'';"
                    + "var sp=ls[i].querySelector('.sdir');if(sp)sp.textContent=favDesc[k]?'↓':'↑';}"
                    + "return false;}"
                    + "function loadFav(){"
                    + "fetch('/api/favorites?sort='+favSortBy).then(function(r){return r.json()}).then(function(d){"
                    // v45: 服务端 favdate 本就倒序、name 正序；需要反方向时前端反转数组（不改后端接口）
                    + "var srvDesc=(favSortBy==='favdate');if(favDesc[favSortBy]!==srvDesc)d.reverse();"
                    // v25: 标题计数按接口实时条数刷新，取消收藏后同步变化
                    + "var c=document.getElementById('favCount');if(c)c.innerHTML=d.length+' 条';"
                    + "var h='';if(!d.length){h='<p>(还没有收藏 — 在播放列表点 ☆ 收藏)</p>';}"
                    + "else{h='<table><tr><th>#</th><th>标题</th><th>收藏时间</th><th>状态</th><th>操作</th></tr>';"
                    + "for(var i=0;i<d.length;i++){var x=d[i];var st=x.downloaded?"
                    + "'<span class=\"pill dl\">✓ '+fmt(x.size)+'</span>':'<span class=\"pill\">未下载</span>';"
                    + "h+='<tr><td>'+esc(x.id)+'</td><td>'+esc(x.title)+'</td><td>'+esc(x.fav_date)+'</td><td>'+st+'</td><td>';"
                    + "if(x.downloaded){var e=encodeURIComponent(x.file);"
                    + "h+='<a class=\"btn\" href=\"/play/'+e+'\">▶ 播放</a> '"
                    + "+'<a class=\"btn tv\" href=\"/api/playontv?name='+e+'\" onclick=\"return tvPlay(this)\">📺 电视</a> '"
                    // v25: 已下载的收藏条目加「⬇ 下载」到电脑（/file/）
                    + "+'<a class=\"btn\" href=\"/file/'+e+'\">⬇ 下载</a> ';}"
                    // v25: 未下载的收藏条目也给「⬇ 下载」，触发后台下载任务（异步，不跳 JSON）
                    + "else{h+='<a class=\"btn\" href=\"/api/download?id='+x.id+'\" "
                    + "onclick=\"return dlFav(this)\">⬇ 下载</a> ';}"
                    + "h+='<a class=\"btn fav on\" href=\"/api/favorite?id='+x.id+'&on=0\" "
                    + "onclick=\"return favToggle(this)\">★ 取消收藏</a></td></tr>';}"
                    + "h+='</table>';}"
                    + "document.getElementById('favList').innerHTML=h;}"
                    + ").catch(function(){document.getElementById('favList').innerHTML='<p>加载失败</p>';});}"
                    + "loadFav();"
                    // 收藏变化后自动刷新本页列表（SSE 推来的 dyn 不含本页，这里自己订阅）
                    + "var es=new EventSource('/api/events');"
                    + "es.addEventListener('update',function(){loadFav();});"
                    + "</script>");
            return sb.toString();
        }

        /**
         * v18: 设备状态页。磁盘使用 + 当前下载任务（进度/网速/重试）。
         * 每 2 秒轮询 /api/list（下载进度是内存态，SSE 指纹也能触发但轮询更稳）。
         */
        private String statusHtml() {
            StringBuilder sb = new StringBuilder();
            sb.append("<h2>📊 设备状态</h2>");
            // v29b: 调试与 APK 安装 —— 去掉操作锁；「关于系统设置页」说明并入调试区
            // v46: 调试区暂存，下面挪到「CPU 与内存」之后
            String debugSection = "<h3>🔧 调试与 APK 安装</h3>"
                    + "<div class=\"bar2\">当前调试状态：<b id=\"adbState\">检测中…</b>"
                    + "<span class=\"st\">（仅电脑 adb 连接需要；网页装 APK 走 HTTP，不受影响）</span></div>"
                    + "<div class=\"bar2\" style=\"background:#fffbe6;border-color:#ffe58f\">"
                    + "<b>⚡ 一键开 USB 调试</b>（重启后调试会断开，点这个即可恢复，无需进设置）<br>"
                    + "<a class=\"btn\" href=\"#\" onclick=\"return setAdb(1)\">开启调试模式（5555）</a> "
                    + "<span class=\"st\" id=\"adbMsg\">需要已授权 WRITE_SECURE_SETTINGS（装机后 adb 执行一次 grant）</span>"
                    + "<div class=\"st\" style=\"margin-top:6px\">"
                    + "关于系统设置页：电视果没有通知栏，网页也无法直接拉起「开发者选项 / 关于设备」。"
                    + "首次开启调试模式：在电视桌面打开 DevEnabler 点按钮 5 → 连点版本号 7 次（只需一次）"
                    + "→ 开发者选项里打开「USB 调试」；重启后点上方「⚡ 一键开 USB 调试」即可。"
                    + "</div></div>"
                    + "<div class=\"bar2\" style=\"background:#f6ffed;border-color:#b7eb8f\">"
                    + "<b>📦 从电脑安装 APK</b>（选电脑上的 apk，上传到电视果安装）<br>"
                    + "<input type=\"file\" id=\"apkFile\" accept=\".apk\" onchange=\"uploadApk()\"> "
                    + "<span class=\"st\" id=\"apkMsg\">未选择文件</span>"
                    + "<div class=\"st\" id=\"apkProgress\" style=\"margin-top:6px\"></div>"
                    + "</div>";
            // v19: CPU / 内存实时区
            sb.append("<h3>CPU 与内存</h3><div class=\"grid\" id=\"sysGrid\"></div>"
                    + "<div class=\"bar2\"><b>内存占用</b><div class=\"track\"><div class=\"fill\" id=\"memFill\" "
                    + "style=\"width:0%\"></div></div><span class=\"st\" id=\"memNote\"></span></div>"
                    + "<div class=\"bar2\"><b>CPU 使用率</b><div class=\"track\"><div class=\"fill\" id=\"cpuFill\" "
                    + "style=\"width:0%\"></div></div><span class=\"st\" id=\"cpuNote\"></span></div>");
            sb.append("<h3>存储空间</h3><div class=\"grid\" id=\"diskGrid\"></div>");
            sb.append("<div class=\"bar2\"><div class=\"track\"><div class=\"fill\" id=\"diskFill\" "
                    + "style=\"width:0%\"></div></div><span class=\"st\" id=\"diskNote\"></span></div>");
            // v47: 调试与 APK 安装移到「当前下载任务」前面
            sb.append(debugSection);
            sb.append("<h3>当前下载任务</h3><div id=\"jobList\">加载中…</div>");
            sb.append("<p class=\"st\">下载进度 / 网速 / 重试次数为实时内存数据，服务重启后清空；"
                    + "已下载文件与收藏状态保存在磁盘，不受影响。</p>");
            sb.append("<script>"
                    // v29b: 调试状态仅展示，不再禁用 APK 安装（网页装 APK 走 HTTP，不依赖 ADB）
                    + "function applyAdbState(on){"
                    + "var st=document.getElementById('adbState');"
                    + "st.textContent=on?'✓ 已开启（USB 调试 / ADB 5555）':'✗ 未开启';"
                    + "st.style.color=on?'#389e0d':'#cf1322';"
                    + "}"
                    + "function setAdb(on){"
                    + "var m=document.getElementById('adbMsg');m.textContent='正在设置...';"
                    + "fetch('/api/setadb?on='+on).then(function(r){return r.json()}).then(function(j){"
                    + "m.textContent=j.ok?('✓ 调试模式已开启（端口 '+(j.tcp_port||'5555')+'）；电脑上执行 adb connect 电视果IP:5555'):('失败: '+(j.msg||''));"
                    + "if(j.ok)applyAdbState(true);"
                    + "}).catch(function(){m.textContent='请求失败';});return false;}"
                    // v27: 上传 APK 到电视果并安装。XMLHttpRequest 拿上传进度，完成后轮询安装结果
                    + "function uploadApk(){"
                    + "var f=document.getElementById('apkFile').files[0];if(!f)return;"
                    + "var msg=document.getElementById('apkMsg'),pg=document.getElementById('apkProgress');"
                    + "if(!/\\.apk$/i.test(f.name)){msg.textContent='✗ 请选择 .apk 文件';return;}"
                    + "msg.textContent='上传中 '+f.name+' ('+fmt(f.size)+')';pg.textContent='';"
                    + "var xhr=new XMLHttpRequest();xhr.open('POST','/api/installapk?name='+encodeURIComponent(f.name));"
                    + "xhr.upload.onprogress=function(e){if(e.lengthComputable)pg.textContent='已上传 '+Math.round(e.loaded*100/e.total)+'%';};"
                    + "xhr.onload=function(){var j={};try{j=JSON.parse(xhr.responseText)}catch(err){};"
                    + "if(!j.ok){msg.textContent='✗ '+(j.msg||'上传失败');pg.textContent='';return;}"
                    + "msg.textContent='✓ 已上传 '+f.name+'，等待电视果安装…';pg.textContent='';pollInstall();};"
                    + "xhr.onerror=function(){msg.textContent='✗ 上传失败';pg.textContent='';};"
                    + "xhr.send(f);}"
                    + "function pollInstall(){var n=0;var t=setInterval(function(){"
                    + "fetch('/api/installstatus').then(function(r){return r.json()}).then(function(j){"
                    + "var pg=document.getElementById('apkProgress');"
                    + "if(j.status==='installing'){pg.textContent='上传完成，等待电视果响应…';}"
                    + "else if(j.status==='confirm'){pg.textContent='⏳ 电视果已弹出安装确认框，请用遥控器点「安装」';}"
                    + "else if(j.status==='success'){clearInterval(t);pg.textContent='✓ 安装成功';}"
                    + "else if(j.status&&j.status.indexOf('fail')===0){clearInterval(t);"
                    + "pg.textContent='✗ 安装失败：'+j.status.substring(5);}"
                    + "if(++n>60)clearInterval(t);}).catch(function(){});},2000);}"
                    + "function fmt(b){if(b==null||b<0)return '未知';if(b<1024)return b+'B';"
                    + "if(b<1048576)return (b/1024).toFixed(1)+'KB';if(b<1073741824)return (b/1048576).toFixed(1)+'MB';"
                    + "return (b/1073741824).toFixed(2)+'GB';}"
                    + "function esc(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;')"
                    + ".replace(/>/g,'&gt;').replace(/\"/g,'&quot;');}"
                    + "function loadStatus(){"
                    + "fetch('/api/list').then(function(r){return r.json()}).then(function(d){"
                    + "var used=d.usedBytes,free=d.freeBytes,total=d.totalBytes,dl=d.downloadBytes;"
                    + "var pct=(total>0&&used>=0)?Math.max(0,Math.min(100,Math.round(used*100/total))):0;"
                    + "document.getElementById('diskGrid').innerHTML="
                    + "'<div class=\"card\"><div class=\"k\">总容量</div><div class=\"v\">'+fmt(total)+'</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">已用（整机）</div><div class=\"v\">'+fmt(used)+'</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">剩余可用</div><div class=\"v\">'+fmt(free)+'</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">已下载占用</div><div class=\"v\">'+fmt(dl)+'</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">下载文件数</div><div class=\"v\">'+(d.fileCount||0)+'</div></div>';"
                    + "document.getElementById('diskFill').style.width=pct+'%';"
                    + "document.getElementById('diskNote').textContent='已用 '+pct+'% · 预留 2GB · 文件数 '+(d.fileCount||0);"
                    + "var recs={};for(var i=0;i<(d.records||[]).length;i++)recs[d.records[i].id]=d.records[i];"
                    // v45: jobs 的 key 是自增数字 id，Object.keys 默认数字升序（旧在前）；倒序让最新任务排最上
                    + "var jobs=d.jobs||{};var ids=Object.keys(jobs).reverse();var h='';"
                    + "if(!ids.length){h='<p>(当前无下载任务)</p>';}else{"
                    + "h='<table><tr><th>#</th><th>标题</th><th>状态</th><th>进度</th><th>已下/总大小</th><th>网速</th><th>重试</th></tr>';"
                    + "for(var i=0;i<ids.length;i++){var k=ids[i],j=jobs[k];"
                    + "var title=recs[k]?esc(recs[k].title):'-';"
                    + "var st=j.status||'';var pill=st==='done'?'<span class=\"pill dl\">✓ 完成</span>':"
                    + "st==='error'?'<span class=\"pill err\">✗ 失败</span>':"
                    + "st==='downloading'?'<span class=\"pill dl\">⏬ 下载中</span>':'<span class=\"pill\">'+esc(st)+'</span>';"
                    + "var pct2=(j.progress!=null&&j.progress>=0)?j.progress:0;"
                    + "var bar='<div class=\"track\" style=\"margin:0\"><div class=\"fill\" style=\"width:'+pct2+'%\"></div></div>'"
                    + "+(pct2>0?'<span class=\"st\">'+pct2+'%</span>':'');"
                    + "var sz=(j.size!=null&&j.size>0)?fmt(j.size):'-';"
                    + "var tot=(j.total!=null&&j.total>0)?fmt(j.total):'-';"
                    + "var spd=(j.speed!=null&&j.speed>0)?fmt(j.speed)+'/s':'-';"
                    + "var retry=j.retry?('<span class=\"pill err\">'+(j.retrying?'重试中 ':'')+j.retry+' 次</span>'):'-';"
                    + "h+='<tr><td>'+esc(k)+'</td><td>'+title+'</td><td>'+pill+'</td><td>'+bar+'</td>'"
                    + "+'<td>'+sz+' / '+tot+'</td><td>'+spd+'</td><td>'+retry+'</td></tr>';}"
                    + "h+='</table>';}"
                    + "document.getElementById('jobList').innerHTML=h;"
                    + "}).catch(function(){});}"
                    // v19: 系统信息（CPU / 内存 / 温度 / 负载）
                    + "function uptimeStr(s){if(s==null||s<0)return '未知';var d=Math.floor(s/86400);"
                    + "var h=Math.floor((s%86400)/3600);var m=Math.floor((s%3600)/60);"
                    + "return (d?d+'天 ':'')+h+'小时 '+m+'分';}"
                    + "function loadSys(){"
                    + "fetch('/api/sysinfo').then(function(r){return r.json()}).then(function(s){"
                    + "applyAdbState(s.adb_enabled===1);"
                    + "function n2(v){return (v!=null&&v>=0)?v.toFixed(1):'--';}"
                    + "var memPct=(s.memTotal>0&&s.memUsed>=0)?Math.max(0,Math.min(100,"
                    + "Math.round(s.memUsed*100/s.memTotal))):0;"
                    + "document.getElementById('sysGrid').innerHTML="
                    + "'<div class=\"card\"><div class=\"k\">CPU 使用率</div><div class=\"v\">'+n2(s.cpuUsage)+'%</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">CPU 温度</div><div class=\"v\">'+n2(s.tempC)+'°C</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">CPU 型号 / 核心</div><div class=\"v\" style=\"font-size:14px\">'"
                    + "+(s.cpuModel||'未知')+' / '+(s.cpuCores||'--')+' 核</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">内存总量</div><div class=\"v\">'+fmt(s.memTotal)+'</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">内存已用</div><div class=\"v\">'+fmt(s.memUsed)+'</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">内存可用</div><div class=\"v\">'+fmt(s.memAvail)+'</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">系统负载 1/5/15</div><div class=\"v\" style=\"font-size:15px\">'"
                    + "+n2(s.load1)+' / '+n2(s.load5)+' / '+n2(s.load15)+'</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">已运行</div><div class=\"v\" style=\"font-size:15px\">'"
                    + "+uptimeStr(s.uptimeSec)+'</div></div>'"
                    + "+'<div class=\"card\"><div class=\"k\">本APP堆内存</div><div class=\"v\">'+fmt(s.appHeap)+'</div></div>';"
                    + "document.getElementById('memFill').style.width=memPct+'%';"
                    + "document.getElementById('memNote').textContent='已用 '+memPct+'% · 可用 '+fmt(s.memAvail)"
                    + "+(s.sysLowMemory?' · 系统内存紧张':'');"
                    + "var usePct=(s.cpuUsage!=null&&s.cpuUsage>=0)?Math.max(0,Math.min(100,Math.round(s.cpuUsage))):0;"
                    + "document.getElementById('cpuFill').style.width=usePct+'%';"
                    + "document.getElementById('cpuNote').textContent='用户 '+n2(s.cpuUser)+'% · 系统 '+n2(s.cpuSystem)"
                    + "+'% · 空闲 '+n2(s.cpuIdle)+'%';"
                    + "}).catch(function(){});}"
                    // v43: 页面切到后台时暂停两个 2 秒轮询，避免电视果被无谓唤醒
                    + "loadStatus();loadSys();"
                    + "var pollT1=setInterval(loadStatus,2000),pollT2=setInterval(loadSys,2000);"
                    + "document.addEventListener('visibilitychange',function(){"
                    + "if(document.hidden){clearInterval(pollT1);clearInterval(pollT2);}"
                    + "else{loadStatus();loadSys();pollT1=setInterval(loadStatus,2000);"
                    + "pollT2=setInterval(loadSys,2000);}});"
                    + "</script>");
            return sb.toString();
        }

        /**
         * v18: 管理页。按名称/大小/日期排序，勾选批量删除，顶部显示磁盘占用。
         */
        /**
         * v24: 「管理」+「已下载」合并页。
         * 两者原本都是 dlDir.listFiles() 的同一批磁盘文件，故合并为一页：
         * - 保留管理页的：按名称/大小/日期排序、勾选全选、批量删除、磁盘占用
         * - 从已下载页迁入：大文件名（可选中复制）、⬇ 下载到电脑、完整下载目录路径
         * - 新增：按文件名切换收藏（/api/favfile）、SSE 订阅自动刷新
         * /downloads 路由改为 302 重定向到本页，旧书签不会 404。
         */
        private String manageHtml() {
            StringBuilder sb = new StringBuilder();
            sb.append("<h2>🔧 管理 / 已下载文件</h2>");
            // v24: 下载目录完整路径（纯文本，鼠标选中即可复制粘贴到电脑）
            sb.append("<div class=\"bar2\"><b>下载目录（选中复制）</b><br>"
                    + "<code style=\"user-select:all;word-break:break-all;background:#f5f5f5;padding:4px 8px;"
                    + "border-radius:4px;display:inline-block\">" + esc(dlDir.getAbsolutePath()) + "</code>"
                    + "<br><span class=\"st\">电视果上的实际路径，文件名也可直接选中复制。"
                    + "点「⬇ 下载」把文件存到电脑。需要在资源管理器里浏览可到主页打开 WebDAV 说明（只读）。</span></div>");
            sb.append("<div class=\"bar2\" id=\"manageDisk\">存储空间加载中…</div>");
            // v39: 排序「日期 → 名称 → 大小」，每列带正/倒序箭头；默认 日期倒序、名称正序、大小倒序
            //      再点当前列切换方向。WebDAV 入口只在主页/说明页保留
            sb.append("<div class=\"toolbar\">排序："
                    + "<a href=\"#\" class=\"on\" onclick=\"return mgrSort(this)\" data-s=\"date\" "
                    + "title=\"再点一次切换正序/倒序\">按日期 <span class=\"sdir\">↓</span></a>"
                    + "<a href=\"#\" onclick=\"return mgrSort(this)\" data-s=\"name\" "
                    + "title=\"再点一次切换正序/倒序\">按名称 <span class=\"sdir\">↑</span></a>"
                    + "<a href=\"#\" onclick=\"return mgrSort(this)\" data-s=\"size\" "
                    + "title=\"再点一次切换正序/倒序\">按大小 <span class=\"sdir\">↓</span></a>"
                    + "<span style=\"flex:1\"></span>"
                    + "<label><input type=\"checkbox\" id=\"selAll\" onchange=\"mgrSelAll(this.checked)\"> 全选</label>"
                    + "<a href=\"#\" id=\"delSel\" onclick=\"return mgrDelSel()\" "
                    + "style=\"background:#ff4d4f;color:#fff\">✕ 删除选中</a>"
                    + "</div><div id=\"mgrList\">加载中…</div>");
            sb.append("<p class=\"st\">共 <b id=\"mgrCount\">…</b> 个文件，占用 <b id=\"mgrSum\">…</b>。"
                    + "点当前排序项可切换正序 ↑ / 倒序 ↓；删除不可恢复；收藏文件也可在此手动删除，"
                    + "空间不足时系统仍按「先未收藏、后收藏」顺序自动清理。"
                    + "本页订阅 SSE，有投屏/下载完成会自动刷新（已勾选的文件会保留选中）。</p>");
            sb.append("<script>"
                    + "function fmt(b){if(b==null||b<0)return '未知';if(b<1048576)return b+'B';"
                    + "if(b<1073741824)return (b/1048576).toFixed(1)+'MB';return (b/1073741824).toFixed(2)+'GB';}"
                    + "function esc(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;')"
                    + ".replace(/>/g,'&gt;').replace(/\"/g,'&quot;');}"
                    + "function dt(ms){if(!ms)return '-';var d=new Date(ms);"
                    + "return d.getFullYear()+'-'+('0'+(d.getMonth()+1)).slice(-2)+'-'+('0'+d.getDate()).slice(-2)+' '"
                    + "+('0'+d.getHours()).slice(-2)+':'+('0'+d.getMinutes()).slice(-2);}"
                    // v37: SSE 刷新时保留勾选状态；数据没变则干脆不重建 DOM
                    // v39: 默认 日期倒序 / 名称正序 / 大小倒序；再点当前列切换方向
                    + "var mgrSortBy='date',mgrDesc={date:true,name:false,size:true},mgrTimer=null,mgrSig='';"
                    + "function mgrSort(a){var s=a.getAttribute('data-s');"
                    + "if(s===mgrSortBy)mgrDesc[s]=!mgrDesc[s];else mgrSortBy=s;"
                    + "mgrSig='';loadMgr();"
                    + "var ls=document.querySelectorAll('.toolbar a[data-s]');for(var i=0;i<ls.length;i++){"
                    + "var k=ls[i].getAttribute('data-s');ls[i].className=(k===mgrSortBy)?'on':'';"
                    + "var sp=ls[i].querySelector('.sdir');if(sp)sp.textContent=mgrDesc[k]?'↓':'↑';}"
                    + "return false;}"
                    + "function loadMgr(){"
                    + "fetch('/api/list').then(function(r){return r.json()}).then(function(d){"
                    // v38: 与主页「存储空间」一致：bar2 + 进度条 + 说明行（数据由 /api/list 提供）
                    + "var tb=d.totalBytes||0,ub=d.usedBytes||0;"
                    + "var pct=tb>0&&ub>=0?Math.min(100,Math.max(0,Math.floor(ub*100/tb))):0;"
                    + "document.getElementById('manageDisk').innerHTML='<b>存储空间</b>　总容量 '+fmt(d.totalBytes)"
                    + "+' · 已用 '+fmt(d.usedBytes)+' · 剩余 '+fmt(d.freeBytes)"
                    + "+' · 已下载占用 '+fmt(d.downloadBytes)+'（'+(d.fileCount||0)+' 个文件）'"
                    + "+'<div class=\"track\"><div class=\"fill\" style=\"width:'+pct+'%\"></div></div>'"
                    + "+'<div class=\"st\">已用 '+pct+'% · 总容量为电视果整机存储，下载与系统共用"
                    + " · 空间不足时自动删除最旧文件</div>';}).catch(function(){});"
                    + "fetch('/api/files?sort='+mgrSortBy).then(function(r){return r.json()}).then(function(d){"
                    // v39: 服务端 date 本来倒序、name/size 正序；需要反方向时前端反转数组（不改后端接口）
                    + "var srvDesc=(mgrSortBy==='date');if(mgrDesc[mgrSortBy]!==srvDesc)d.reverse();"
                    // v37: 文件清单没变就不重绘（SSE 指纹含剩余空间/投屏时间，会频繁误触发）
                    + "var sig=d.length+':';for(var i=0;i<d.length;i++){var y=d[i];"
                    + "sig+=y.name+'#'+y.size+'#'+y.date+'#'+(y.favorite?1:0)+'|';}"
                    + "if(sig===mgrSig)return;mgrSig=sig;"
                    // v37: 重绘前记下已勾选的文件名，重绘后按文件名恢复（按文件名而非下标，排序/删除后仍准确）
                    + "var picked={},old=document.querySelectorAll('#mgrList .mchk'),sy=window.pageYOffset||0;"
                    + "for(var i=0;i<old.length;i++)if(old[i].checked)picked[old[i].value]=1;"
                    + "var h='',sum=0;if(!d.length){h='<p>(还没有下载文件)</p>';}else{"
                    // v24: 沿用已下载页的列表式排版——第一行大文件名，第二行大小/日期/收藏，第三行操作按钮
                    + "h='<ul style=\"list-style:none;padding:0;margin:0\">';"
                    + "for(var i=0;i<d.length;i++){var x=d[i],e=encodeURIComponent(x.name);sum+=x.size;"
                    + "h+='<li style=\"padding:12px 0;border-bottom:1px solid #e5e5e5\">'"
                    + "+'<div style=\"display:flex;align-items:flex-start;gap:10px\">'"
                    + "+'<input type=\"checkbox\" class=\"mchk\" value=\"'+e+'\" style=\"margin-top:6px\">'"
                    + "+'<div style=\"flex:1;min-width:0\">'"
                    + "+'<div style=\"font-size:16px;font-weight:600;line-height:1.4;word-break:break-all;user-select:all;cursor:text\">'+esc(x.name)+'</div>'"
                    + "+'<div class=\"st\" style=\"margin:3px 0 6px;user-select:all;cursor:text\">'+fmt(x.size)+' · '+dt(x.date)"
                    + "+(x.favorite?' · <span class=\"pill fav\">★ 收藏</span>':'')+'</div>'"
                    + "+'<div style=\"line-height:2\">'"
                    + "+'<a href=\"/play/'+e+'\">▶ 电脑播放</a> · '"
                    + "+'<a href=\"/api/playontv?name='+e+'\" onclick=\"return tvPlay(this)\">📺 电视播放</a> · '"
                    + "+'<a href=\"/file/'+e+'\">⬇ 下载</a> · '"
                    + "+'<a href=\"#\" data-n=\"'+e+'\" data-on=\"'+(x.favorite?1:0)+'\" onclick=\"return mgrFav(this)\">'+(x.favorite?'★ 取消收藏':'☆ 收藏')+'</a> · '"
                    + "+'<a href=\"/api/delete?name='+e+'\" class=\"btn del\" onclick=\"return mgrDel(this)\">✕ 删除</a>'"
                    + "+'</div></div></div></li>';}"
                    + "h+='</ul>';}"
                    + "document.getElementById('mgrList').innerHTML=h;"
                    // v37: 恢复勾选/全选状态与滚动位置，避免 SSE 自动刷新打断批量删除操作
                    + "var cs=document.querySelectorAll('#mgrList .mchk'),kept=0;"
                    + "for(var i=0;i<cs.length;i++)if(picked[cs[i].value]){cs[i].checked=true;kept++;}"
                    + "var sa=document.getElementById('selAll');if(sa)sa.checked=(cs.length>0&&kept===cs.length);"
                    + "window.scrollTo(0,sy);"
                    + "document.getElementById('mgrCount').textContent=d.length;"
                    + "document.getElementById('mgrSum').textContent=fmt(sum);"
                    + "}).catch(function(){document.getElementById('mgrList').innerHTML='<p>加载失败</p>';});}"
                    + "function mgrSelAll(on){var cs=document.querySelectorAll('.mchk');"
                    + "for(var i=0;i<cs.length;i++)cs[i].checked=on;}"
                    + "function mgrDelSel(){var cs=document.querySelectorAll('.mchk'),ns=[];"
                    + "for(var i=0;i<cs.length;i++)if(cs[i].checked)ns.push(cs[i].value);"
                    + "if(!ns.length){alert('请先勾选要删除的文件');return false;}"
                    + "if(!confirm('确定删除选中的 '+ns.length+' 个文件? 不可恢复'))return false;"
                    + "fetch('/api/deletebatch?names='+ns.join('|')).then(function(r){return r.json()}).then(function(j){"
                    + "alert('已删除 '+j.deleted+' 个'+(j.failed?'，失败 '+j.failed+' 个':''));loadMgr();}"
                    + ").catch(function(){alert('删除请求失败');});return false;}"
                    // v24: 单行删除用自己的局部刷新，不整页 reload，保留排序与勾选状态
                    + "function mgrDel(a){if(!confirm('删除此文件? 不可恢复'))return false;"
                    + "fetch(a.href).then(function(r){return r.json()}).then(function(j){"
                    + "if(!j.ok)alert('删除失败');loadMgr();}).catch(function(){alert('删除请求失败');});return false;}"
                    // v24: 按文件名切换收藏（同标题多条记录由服务端统一切换）
                    + "function mgrFav(a){var n=a.getAttribute('data-n'),on=a.getAttribute('data-on')==='1';"
                    + "a.textContent='⏳ …';fetch('/api/favfile?name='+n+'&on='+(on?0:1))"
                    + ".then(function(r){return r.json()}).then(function(j){"
                    + "if(!j.ok)alert('该文件没有对应的投屏记录，无法标记收藏');loadMgr();}"
                    + ").catch(function(){alert('收藏请求失败');loadMgr();});return false;}"
                    // v24: SSE 只当"数据变了"的信号（载荷是主页 HTML 片段，管理页忽略内容）；600ms 防抖
                    + "function mgrSchedule(){if(mgrTimer)clearTimeout(mgrTimer);"
                    + "mgrTimer=setTimeout(function(){mgrTimer=null;loadMgr();},600);}"
                    + "var mgrEs=new EventSource('/api/events');mgrEs.addEventListener('update',mgrSchedule);"
                    + "loadMgr();"
                    + "</script>");
            return sb.toString();
        }
    }

    // ===== v18: 收藏列表 / 文件列表 JSON =====

    /** 收藏记录列表：sort=favdate(默认,收藏时间倒序)|name(文件名) */
    private JSONArray favoritesJson(String sort) {
        JSONArray out = new JSONArray();
        JSONArray arr = store.all();
        List<JSONObject> favs = new ArrayList<JSONObject>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.optJSONObject(i);
            if (r != null && r.optBoolean("favorite", false)) favs.add(r);
        }
        final boolean byName = "name".equalsIgnoreCase(sort);
        Collections.sort(favs, new Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                if (byName) {
                    String na = safeFilename(a.optString("title", "")) + ".mp4";
                    String nb = safeFilename(b.optString("title", "")) + ".mp4";
                    return na.compareToIgnoreCase(nb);
                }
                // 默认按收藏时间倒序（新的在前）
                return b.optString("fav_date", "").compareTo(a.optString("fav_date", ""));
            }
        });
        for (JSONObject r : favs) {
            JSONObject o = new JSONObject();
            String[] keys = {"id", "title", "site_id", "record_date", "duration", "fav_date", "video_url"};
            for (String k : keys) {
                try { o.put(k, r.opt(k)); } catch (Exception ignored) {}
            }
            String fn = safeFilename(r.optString("title", "video")) + ".mp4";
            File f = new File(dlDir, fn);
            try {
                o.put("file", fn);
                o.put("downloaded", f.isFile());
                o.put("size", f.isFile() ? f.length() : 0);
            } catch (Exception ignored) {}
            out.put(o);
        }
        return out;
    }

    /**
     * v21 优化：预计算"收藏文件文件名集合"，只遍历记录一次。
     * 旧实现 isFavoriteFile() 对每个文件都遍历全部记录（224 文件 × 407 记录 = 9 万次
     * safeFilename 计算），/api/files 实测要 14 秒。现在改成先算一遍集合再 O(1) 查表。
     */
    private Set<String> favoriteFileNames() {
        Set<String> set = new HashSet<String>();
        JSONArray arr = store.all();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.optJSONObject(i);
            if (r != null && r.optBoolean("favorite", false)) {
                set.add(safeFilename(r.optString("title", "video")) + ".mp4");
            }
        }
        return set;
    }

    /** 已下载文件清单：sort=name(默认)|size|date，供管理页排序 */
    private JSONArray filesJson(String sort) {
        JSONArray out = new JSONArray();
        File[] fs = dlDir.listFiles();
        List<File> list = new ArrayList<File>();
        if (fs != null) for (File f : fs) if (f.isFile()) list.add(f);
        final String s = (sort == null || sort.isEmpty()) ? "name" : sort.toLowerCase(Locale.US);
        Collections.sort(list, new Comparator<File>() {
            public int compare(File a, File b) {
                if ("size".equals(s)) return Long.compare(a.length(), b.length());
                if ("date".equals(s)) return Long.compare(b.lastModified(), a.lastModified());
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        Set<String> favNames = favoriteFileNames(); // v21: 只算一次，避免 N×M 嵌套
        for (File f : list) {
            JSONObject o = new JSONObject();
            try {
                o.put("name", f.getName());
                o.put("size", f.length());
                o.put("date", f.lastModified());
                o.put("favorite", favNames.contains(f.getName()));
            } catch (Exception ignored) {}
            out.put(o);
        }
        return out;
    }

    // ===== 工具方法 =====
    // v34: 删除 ALIAS_HOST 常量（tvguo.com 别名不可访问，页面统一用 localIp() 真实地址）

    private long freeBytes() {
        try { return new StatFs(dlDir.getPath()).getAvailableBytes(); }
        catch (Exception e) { return -1; }
    }

    /** 存储总容量（整个 /data 分区，下载与系统数据共用） */
    private long totalBytes() {
        try { return new StatFs(dlDir.getPath()).getTotalBytes(); }
        catch (Exception e) { return -1; }
    }

    /** 已用容量 = 总容量 - 可用 */
    private long usedBytes() {
        long t = totalBytes(), f = freeBytes();
        return (t > 0 && f >= 0) ? (t - f) : -1;
    }

    /** 本 APP 下载目录实际占用（只统计下载的文件） */
    private long downloadBytes() {
        long sum = 0;
        File[] fs = dlDir.listFiles();
        if (fs != null) for (File f : fs) if (f.isFile()) sum += f.length();
        return sum;
    }

    /** 已下载文件个数 */
    private int fileCount() {
        File[] fs = dlDir.listFiles();
        int n = 0;
        if (fs != null) for (File f : fs) if (f.isFile()) n++;
        return n;
    }

    // ===== v19: 系统实时信息（CPU / 内存 / 温度 / 负载）=====
    /** 读文本文件第一行，失败返回 null。/proc 节点普遍很小，逐行读足够。 */
    private static String readFirstLine(String path) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader(path));
            return br.readLine();
        } catch (Exception e) {
            return null;
        } finally {
            if (br != null) try { br.close(); } catch (Exception ignored) {}
        }
    }

    /** CPU 型号：优先 Hardware（Amlogic），再试 model name */
    private static String readCpuModel() {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/cpuinfo"));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("Hardware") || line.startsWith("model name")) {
                    int p = line.indexOf(':');
                    if (p > 0) return line.substring(p + 1).trim();
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (br != null) try { br.close(); } catch (Exception ignored) {}
        }
        return "未知";
    }

    /** /proc/stat 首行采样：{总时间, 用户态, 系统态, 空闲态}，单位 jiffies（累计值） */
    private static long[] readCpuStat() {
        String line = readFirstLine("/proc/stat");
        if (line == null || !line.startsWith("cpu ")) return null;
        String[] p = line.trim().split("\\s+");
        if (p.length < 5) return null;
        try {
            long user = Long.parseLong(p[1]);
            long nice = Long.parseLong(p[2]);
            long system = Long.parseLong(p[3]);
            long idle = Long.parseLong(p[4]);
            long iowait = p.length > 5 ? Long.parseLong(p[5]) : 0;
            long irq = p.length > 6 ? Long.parseLong(p[6]) : 0;
            long softirq = p.length > 7 ? Long.parseLong(p[7]) : 0;
            long steal = p.length > 8 ? Long.parseLong(p[8]) : 0;
            long total = user + nice + system + idle + iowait + irq + softirq + steal;
            // 用户态含 nice；系统态含 irq/softirq/steal；空闲态含 iowait
            return new long[]{total, user + nice, system + irq + softirq + steal, idle + iowait};
        } catch (Exception e) {
            return null;
        }
    }

    /** CPU 使用率：间隔 300ms 两次采样取差值。返回 {总使用率, 用户%, 系统%, 空闲%}，失败返回 -1 */
    private static double[] cpuUsage() {
        double[] fail = new double[]{-1, -1, -1, -1};
        long[] a = readCpuStat();
        if (a == null) return fail;
        try { Thread.sleep(300); } catch (Exception ignored) {}
        long[] b = readCpuStat();
        if (b == null) return fail;
        long dTotal = b[0] - a[0];
        if (dTotal <= 0) return fail;
        double user = (b[1] - a[1]) * 100.0 / dTotal;
        double system = (b[2] - a[2]) * 100.0 / dTotal;
        double idle = (b[3] - a[3]) * 100.0 / dTotal;
        double used = 100.0 - idle;
        return new double[]{used < 0 ? 0 : used, user < 0 ? 0 : user,
                system < 0 ? 0 : system, idle < 0 ? 0 : idle};
    }

    /** CPU 温度：/sys/class/thermal/thermal_zone0/temp（单位 m°C），返回摄氏度，无节点返回 -1 */
    private static double readTempC() {
        String s = readFirstLine("/sys/class/thermal/thermal_zone0/temp");
        if (s == null) return -1;
        try {
            double v = Double.parseDouble(s.trim());
            return v > 10000 ? v / 1000.0 : v; // 大于 10000 说明是毫摄氏度
        } catch (Exception e) {
            return -1;
        }
    }

    /** 系统负载：/proc/loadavg 前三个值（1/5/15 分钟） */
    private static double readLoad(int idx) {
        String s = readFirstLine("/proc/loadavg");
        if (s == null) return -1;
        String[] p = s.trim().split("\\s+");
        if (p.length <= idx) return -1;
        try { return Double.parseDouble(p[idx]); } catch (Exception e) { return -1; }
    }

    /** 内存：/proc/meminfo → {MemTotal, MemAvailable, SwapTotal, SwapFree}，单位字节 */
    private static long[] readMemInfo() {
        long[] r = new long[]{-1, -1, -1, -1};
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/meminfo"));
            String line;
            while ((line = br.readLine()) != null) {
                String[] p = line.split(":");
                if (p.length < 2) continue;
                String k = p[0].trim();
                String v = p[1].trim().split("\\s+")[0];
                try {
                    long kb = Long.parseLong(v);
                    if (k.equals("MemTotal")) r[0] = kb * 1024;
                    else if (k.equals("MemAvailable")) r[1] = kb * 1024;
                    else if (k.equals("SwapTotal")) r[2] = kb * 1024;
                    else if (k.equals("SwapFree")) r[3] = kb * 1024;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        } finally {
            if (br != null) try { br.close(); } catch (Exception ignored) {}
        }
        return r;
    }

    /** 开机运行时长（秒）：/proc/uptime 第一个值 */
    private static double readUptime() {
        String s = readFirstLine("/proc/uptime");
        if (s == null) return -1;
        String[] p = s.trim().split("\\s+");
        try { return Double.parseDouble(p[0]); } catch (Exception e) { return -1; }
    }

    /** v19: 汇总系统实时信息为 JSON，供 /api/sysinfo 返回 */
    private JSONObject sysInfoJson() {
        JSONObject js = new JSONObject();
        try {
            js.put("cpuCores", Runtime.getRuntime().availableProcessors());
            js.put("cpuModel", readCpuModel());
            double[] cpu = cpuUsage();
            js.put("cpuUsage", cpu[0]);
            js.put("cpuUser", cpu[1]);
            js.put("cpuSystem", cpu[2]);
            js.put("cpuIdle", cpu[3]);
            js.put("tempC", readTempC());
            js.put("load1", readLoad(0));
            js.put("load5", readLoad(1));
            js.put("load15", readLoad(2));
            long[] mem = readMemInfo();
            js.put("memTotal", mem[0]);
            js.put("memAvail", mem[1]);
            js.put("memUsed", (mem[0] > 0 && mem[1] >= 0) ? (mem[0] - mem[1]) : -1);
            js.put("swapTotal", mem[2]);
            js.put("swapFree", mem[3]);
            js.put("uptimeSec", readUptime());
            // APP 自身内存：本机堆分配大小；系统层面可用内存阈值由 ActivityManager 给出
            js.put("appHeap", Debug.getNativeHeapAllocatedSize());
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                js.put("sysAvailMem", mi.availMem);
                js.put("sysThreshold", mi.threshold);
                js.put("sysLowMemory", mi.lowMemory);
            }
            // v29: USB 调试（ADB）状态，供状态页判断能否从电脑安装 APK
            js.put("adb_enabled", Settings.Global.getInt(
                    ctx.getContentResolver(), Settings.Global.ADB_ENABLED, 0));
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                js.put("adb_port", String.valueOf(sp.getMethod("get", String.class)
                        .invoke(null, "service.adb.tcp.port")));
            } catch (Throwable ignored) {
                js.put("adb_port", "");
            }
        } catch (Exception e) {
            Log.w("CastList", "sysInfo: " + e.getMessage());
        }
        return js;
    }

    /** 本机局域网 IP（页面与播放页显示真实地址用，DHCP 换 IP 后自动更新） */
    private String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address
                            && !a.isLinkLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return "192.168.1.1"; // 兜底（通用示例地址）
    }

    private static String param(String query, String key) {
        if (query == null) return "";
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals(key)) return urlDecode(kv[1]);
        }
        return "";
    }

    private static String urlDecode(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); }
        catch (Exception e) { return s; }
    }

    private static String urlEncode(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); }
        catch (Exception e) { return s; }
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String fmtSize(long b) {
        if (b < 0) return "未知";
        if (b < 1024) return b + "B";
        if (b < 1048576) return String.format("%.1fKB", b / 1024.0);
        if (b < 1073741824) return String.format("%.1fMB", b / 1048576.0);
        return String.format("%.2fGB", b / 1073741824.0);
    }

    /** v44: 正则预编译 —— 旧版每次 replaceAll 都重新编译 Pattern，
     *  而 deletefull/favfile/列表渲染会对每条记录调用，400+ 条时开销明显。 */
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("[\\\\/:*?\"<>|\\r\\n]");

    private static String safeFilename(String s) {
        if (s == null || s.isEmpty()) s = "video";
        String cleaned = SAFE_FILENAME_PATTERN.matcher(s).replaceAll("_").trim();
        if (cleaned.length() > 80) cleaned = cleaned.substring(0, 80);
        return cleaned;
    }
}
