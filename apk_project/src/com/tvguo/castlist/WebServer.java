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
import java.util.regex.*;

/**
 * 局域网 HTTP 服务（纯 ServerSocket 实现，零第三方依赖）。
 * 监听 0.0.0.0:18090，手机和 PC 同 WiFi 浏览器即可访问。
 *
 * 路由：
 *   GET /                 → 播放列表页（HTML）
 *   GET /api/list         → 记录 + 下载任务状态（JSON）
 *   GET /api/download?id=N → 触发后台下载
 *   GET /api/delete?name=X → 删除已下载文件（管理页用，不动历史记录）
 *   GET /api/deletefull?id=N&uuid=X → v30: 删文件 + 删播放历史；build 50: 校验 uuid 防误删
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
    /** UI-4 build 69: 网页构建徽标（layout.html 的 {{BUILD}}） */
    private static final String BUILD_TAG = "build 72";
    /** UI-4: 模板缓存——assets/ui/ 下文件只读一次；Java8 非静态内部类不能放 static，故放外层类 */
    private static final Map<String, String> UI_CACHE = new ConcurrentHashMap<>();
    /** UI-4: 模板占位符 {{KEY}}，一次性替换，注入内容不再二次解析 */
    private static final Pattern UI_TOKEN = Pattern.compile("\\{\\{([A-Z_]+)\\}\\}");
    /** 外观设置允许覆盖的 CSS 变量白名单（防止 CSS 注入） */
    private static final Set<String> THEME_KEYS = new HashSet<>(Arrays.asList(
            "--accent", "--accent-2", "--accent-ink", "--brand-deep", "--brand-mid",
            "--brand-edge", "--brand-light", "--toast-edge", "--ink", "--tint",
            "--line", "--warn", "--danger", "--muted"));
    /** build 51 (R5): 单条请求行/请求头 16KB 上限，超限回 431，避免无界读行吃内存/被中间设备截断 */
    private static final int MAX_LINE_BYTES = 16 * 1024;
    /** CR-12: 请求头行数与累计字节上限（超限回 431），防止构造海量 header 耗尽内存 */
    private static final int MAX_HEADER_LINES = 100;
    private static final long MAX_HEADER_BYTES = 64L * 1024;
    /** build 51 (R5): 请求行超限专用异常（放外层，Java8 非静态内部类不能放 static） */
    private static class LineTooLongException extends java.io.IOException {
        private static final long serialVersionUID = 1L;
        LineTooLongException(String msg) { super(msg); }
    }
    /** 下载后给系统预留的最小可用空间（2GB），低于此值就淘汰旧文件 */
    private static final long RESERVE_BYTES = 2L * 1024 * 1024 * 1024;
    private final Context ctx;
    private final Store store;
    private final File dlDir;
    private final Map<String, JSONObject> jobs = new ConcurrentHashMap<>();
    // 复审 P1-1: 正在下载的临时文件集合。ensureSpace() 绝不能删别人的 .part/.restart/.old，
    // 否则并发下载互杀、甚至把截断文件发布成完成态。文件名在下载线程进入时登记、退出时移除。
    private final Set<String> activePartFiles = Collections.newSetFromMap(
            new ConcurrentHashMap<String, Boolean>());

    // ===== CR-06: job 对象跨线程读写同步 =====
    // ConcurrentHashMap 只保证 map 结构线程安全，值里的 JSONObject 内部是普通 LinkedHashMap。
    // 下载线程每秒写 size/speed/progress/retry，HTTP / SSE 线程同时遍历并 optString/optBoolean，
    // 存在竞态（读到中间态、极端情况 ConcurrentModificationException）。
    // 约定：发布后的 job 一律通过 jobPut() 写、通过 jobSnapshot()/jobStatus()/jobRetrying() 读。
    /** 线程安全地写一个 job 字段 */
    private static void jobPut(JSONObject job, String key, Object val) {
        if (job == null) return;
        synchronized (job) {
            // 复审 P0-1: 这里曾误写成 jobPut(job, key, val) 自我递归，
            // 第一次写 job 就 StackOverflowError（Error 不被 catch(Exception) 兜住），
            // 下载线程直接死亡、job 永久停在 downloading。必须是 job.put()。
            try { job.put(key, val); } catch (Exception ignored) {}
        }
    }

    /** 取 job 的深拷贝快照，供序列化 / 渲染使用（避免遍历时被别人改） */
    private static JSONObject jobSnapshot(JSONObject job) {
        if (job == null) return null;
        synchronized (job) {
            try { return new JSONObject(job.toString()); } catch (Exception e) { return new JSONObject(); }
        }
    }

    /** 只读 status（不分配对象，SSE 指纹每秒调用） */
    private static String jobStatus(JSONObject job) {
        if (job == null) return "";
        synchronized (job) {
            try { return job.optString("status", ""); } catch (Exception e) { return ""; }
        }
    }

    /** 只读 retrying（不分配对象，SSE 指纹每秒调用） */
    private static boolean jobRetrying(JSONObject job) {
        if (job == null) return false;
        synchronized (job) {
            try { return job.optBoolean("retrying", false); } catch (Exception e) { return false; }
        }
    }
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
        // M1: 给旧记录补「实际落盘文件名」，只写字段、不动任何磁盘文件
        migrateFileFields();
    }

    @Override
    public void run() {
        running = true;
        try {
            server = new ServerSocket(PORT);
            // 复审 P2-8: stop() 可能已在此线程尚未绑定时执行过（server 当时为 null）。
            // 绑定成功后再查一次标志，若已停止立刻关闭并退出，避免旧实例占住 18090。
            if (!running) {
                server.close();
                server = null;
                Log.w("CastList", "HTTP server stopped during startup, released port");
                return;
            }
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
        // 复审 P2-8: stop() 在 run() 之前执行时 server 为 null，run() 里的二次检查
        // 会自行 close 并退出；这里不 join（MainService.onDestroy 在主线程，join 会阻塞 ANR）。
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
            String fn = recFileName(r); // M1: 用记录实际文件名，不再按标题反推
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
        // 复审 P2-2: 原实现是 check-then-act（jobs.get → jobs.put），Poller 自动下载
        // 与用户手点并发时两个线程都可能看到 null 而各自启动，写同一个 .part 并把 job 互相覆盖。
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
        // putIfAbsent 原子占位：只有一个线程能成功发布 job，另一个立即返回。
        // 已 done/error 的旧任务允许被新任务替换（用户主动重试语义）。
        JSONObject prev = jobs.putIfAbsent(id, j);
        if (prev != null) {
            if ("downloading".equals(jobStatus(prev))) return;
            jobs.put(id, j); // 旧任务已结束 → 替换
        }

        // CR-07: pool.execute 在 try 之外，服务 stop()（pool.shutdownNow()）与重建竞态时
        // 会抛 RejectedExecutionException 且无人捕获 → job 永远停在 "downloading"，
        // 前端一直转圈，而上面的防重入检查又会一直拒绝重试，彻底卡死。
        // 这里失败时改写为 error 态，让前端能显示失败、用户可以重新点下载。
        try {
            pool.execute(new Runnable() {
            @Override
            public void run() {
                String fname = rec.optString("title", "video");
                try {
                    String url = rec.optString("video_url", "");
                    // M1: 按「实际文件名」下载。同名不同片自动另存为「标题 (2).mp4」，永不覆盖旧片。
                    fname = allocFileName(id, rec);
                    // v17: 同文件名串行化。两个 id 指向同一视频时，后一个等前一个完成后
                    //      走 downloadProgressive 的 "already complete" 快路径，不再重写文件。
                    synchronized (lockFor(fname)) {
                        // 复审 P1-1: 登记所有可能的临时文件名，ensureSpace() 一律跳过
                        activePartFiles.add(fname + ".part." + id);
                        activePartFiles.add(fname + ".part." + id + ".restart");
                        File finalOut = new File(dlDir, fname);
                        // A02 安全网：写入带记录 id 的临时文件，完成后再原子发布到正式名。
                        // 好处 ① 两个同名不同片的任务各写各的，不会交错损坏；
                        //      ② "already complete" 快路径只认本记录自己上次的临时文件，
                        //         不再因为「同名 + 长度恰好相同」就把别的影片当成已完成；
                        //      ③ 下载失败时正式文件保持原样，不会留下半截或被清空。
                        File out = new File(dlDir, fname + ".part." + id);

                        // v12: HLS 分片流 → 单独走 m3u8 合并逻辑（传 id 做临时文件名，防同标题并发冲突）
                        if (url.toLowerCase(Locale.US).contains("m3u8")) {
                            long size = downloadHls(url, out, id);
                            requireNonEmpty(out, size);
                            publishFile(out, finalOut);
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
                        requireNonEmpty(out, total);
                        publishFile(out, finalOut);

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
                        File partial = new File(dlDir, new File(fname).getName() + ".part." + id);
                        if (partial.exists()) err.put("size", partial.length());
                    } catch (Exception ignored) {}
                    jobs.put(id, err);
                    Log.w("CastList", "download fail: " + e.getMessage());
                } finally {
                    activePartFiles.remove(fname + ".part." + id);
                    activePartFiles.remove(fname + ".part." + id + ".restart");
                    // v17: 锁对象常驻 map（同名复用），这里不 remove，避免等待线程拿到不同锁
                }
            }
            });
        } catch (java.util.concurrent.RejectedExecutionException ree) {
            // CR-07: 线程池已 shutdown（服务正在停止或与重建竞态）。写 error 态而非留 downloading，
            // 否则前端永远转圈且防重入检查会一直拒绝重试。
            JSONObject err = new JSONObject();
            try {
                err.put("status", "error");
                err.put("msg", "服务正在重启，请稍后重新下载");
                err.put("retrying", false);
            } catch (Exception ignored) {}
            jobs.put(id, err);
            Log.w("CastList", "startDownload rejected (pool shutdown): #" + id);
        }
    }

    /**
     * v12: 普通 HTTP(S) 文件下载，带断点续传 + 416 自愈。
     * 流程：HEAD 探测远端真实长度 → 本地文件比远端小才带 Range 续传；
     * 若服务端不支持 HEAD/长度未知，则退回"有残片即续传"，遇 416 删残片整文件重下一次。
     * @return 最终文件总字节数
     */
    private long downloadProgressive(String url, File out, JSONObject job) throws IOException {
        long remoteLen = probeContentLength(url, job);
        // v18: 把远端总长度写进 job，设备状态页据此算进度条
        if (job != null && remoteLen > 0) {
            jobPut(job, "total", remoteLen);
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
                        jobPut(job, "retry", retry);
                        jobPut(job, "retrying", true);
                        jobPut(job, "size", disk);
                        jobPut(job, "speed", 0);
                        jobPut(job, "msg", "连接中断，重试第 " + retry + " 次…");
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
            if (job != null) { jobPut(job, "retrying", false); }
            continue;
        }
        if (job != null) { jobPut(job, "retrying", false); }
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
                    jobPut(job, "retry", retry);
                    jobPut(job, "retrying", true);
                    jobPut(job, "size", total);
                    jobPut(job, "msg", "传输未完成，重试第 " + retry + " 次…");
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
        if (job != null) { jobPut(job, "retrying", false); }
        return total;
    }

    /**
     * 读取远端 Content-Length；HEAD 失败或未知返回 -1（不阻断下载）。
     * HHZ.3 M3: 同时把强校验标识（ETag 优先，其次 Last-Modified）写进 job，
     * 供续传时发 If-Range 并核对实体是否变化。
     */
    private long probeContentLength(String url, JSONObject job) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            int code = c.getResponseCode();
            if (code >= 200 && code < 400) {
                String validator = c.getHeaderField("ETag");
                if (validator == null || validator.isEmpty()) {
                    validator = c.getHeaderField("Last-Modified");
                }
                if (job != null && validator != null && !validator.isEmpty()) {
                    jobPut(job, "validator", validator);
                }
                String len = c.getHeaderField("Content-Length");
                if (len != null) return Long.parseLong(len);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return -1;
    }

    private long probeContentLength(String url) {
        return probeContentLength(url, null);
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
            // HHZ.3 M3: 续传必须绑定实体。带上首轮探测到的强校验标识，
            // 资源已变化时服务端应返回 200（整份）而不是 206（从旧偏移继续）。
            String savedValidator = (j == null) ? null : j.optString("validator", "");
            if (exist > 0 && savedValidator != null && !savedValidator.isEmpty()) {
                conn.setRequestProperty("If-Range", savedValidator);
            }

            int code = conn.getResponseCode();
            if (code == 416) return -1; // 交给调用方删残片重下
            if (code >= 400) throw new IOException("HTTP " + code);
            // HHZ.3 M2: 204/205 是「无正文」响应。旧实现放行，会把 0 字节当成
            // 完整视频发布，直接把已有的有效成品替换成空文件（实测 empty:
            // job=done / served_bytes=0）。这里一律拒绝。
            if (code == 204 || code == 205) {
                throw new IOException("HTTP " + code + " 无响应正文，拒绝发布");
            }

            // A03: 请求了续传就必须真的拿到 206，且 Content-Range 起点与本地长度吻合。
            // 服务器忽略 Range 直接返回 200 时**绝不追加**——旧实现会把「旧片 + 完整新片」
            // 拼成一个文件并照常报「完成」。此处改为写入全新临时文件，成功后原子替换。
            boolean restart = false;
            if (exist > 0) {
                if (code != 206) {
                    Log.w("CastList", "range ignored (HTTP " + code + "), restart from scratch: "
                            + out.getName());
                    restart = true;
                } else {
                    String cr = conn.getHeaderField("Content-Range");
                    long start = parseContentRangeStart(cr);
                    if (start != exist) {
                        throw new IOException("Content-Range 起点不符（期望 " + exist + "）: " + cr);
                    }
                    // HHZ.3 M3: 起点正确**不代表**是同一个实体。服务端若不理会 If-Range
                    // 仍返回 206，但 ETag 已经变了，说明资源被替换——此时拼接出来的
                    // 是「旧片前半 + 新片后半」的等长假文件（实测 mixed=true，任务还报完成）。
                    // 放弃断点，从头整份重下（exist=0 不带 Range，不会再次进入本分支）。
                    String curEtag = conn.getHeaderField("ETag");
                    if (savedValidator != null && !savedValidator.isEmpty()
                            && curEtag != null && !curEtag.isEmpty()
                            && !curEtag.equals(savedValidator)) {
                        Log.w("CastList", "entity changed during resume (ETag " + savedValidator
                                + " -> " + curEtag + "), restart whole file: " + out.getName());
                        if (j != null) {
                            // 后续续传要绑定**新**实体，否则会拿旧标识再判一次变化
                            jobPut(j, "validator", curEtag);
                        }
                        conn.disconnect();
                        conn = null;
                        return doHttpDownload(url, out, 0, j);
                    }
                }
            }

            // build 49 (R2): 失效直链常返回 200 + text/html 错误页，长度也"正确"。
            // 开写前拒绝明确非媒体的 Content-Type，避免错误页被当成视频发布、覆盖旧副本。
            // 缺失/未知类型一律放行，避免误伤合法源；HLS 仍走 downloadHls。
            String ctype = conn.getHeaderField("Content-Type");
            if (ctype != null) {
                String ct = ctype.toLowerCase(Locale.US);
                int semi = ct.indexOf(';');
                if (semi >= 0) ct = ct.substring(0, semi).trim();
                if (ct.startsWith("text/") || ct.equals("application/json")
                        || ct.equals("application/xml") || ct.endsWith("+xml")
                        || ct.contains("mpegurl")) {
                    throw new IOException("响应非媒体内容: " + ctype);
                }
            }

            long need = -1;
            try { need = Long.parseLong(conn.getHeaderField("Content-Length")); }
            catch (Exception ignored) {}

            // A03: restart 时从 0 开始写独立临时文件，旧成品一个字节都不动
            long base = restart ? 0 : exist;
            File target = restart ? new File(out.getPath() + ".restart") : out;
            ensureSpace(need, target);

            // v17: 用 try-finally 保证中断时也 flush+close，残留字节完整落盘供下次续传
            InputStream is = null;
            FileOutputStream fos = null;
            try {
                is = conn.getInputStream();
                fos = new FileOutputStream(target, base > 0);
                // 复审 P1-1: exist 来自此前 out.length()，若这期间临时文件被清理/替换，
                // append 模式会静默从 0 开始写，而 total 仍从 base 起算 → 发布截断文件还报完成。
                // 打开后立即复核实际长度，不符就整份重下。
                if (fos.getChannel().size() != base) {
                    fos.close();
                    fos = null;
                    Log.w("CastList", "resume target changed before open (expected " + base
                            + "), restart from scratch: " + target.getName());
                    conn.disconnect();
                    conn = null;
                    return doHttpDownload(url, out, 0, j);
                }
                byte[] buf = new byte[65536];
                int n;
                long total = base;
                // v18: 网速/进度采样窗口（每 1 秒算一次，避免频繁写 JSON）
                long t0 = System.currentTimeMillis(), b0 = total;
                long remote = (need > 0) ? (base + need) : j == null ? 0 : j.optLong("total", 0);
                if (j != null) { jobPut(j, "total", remote); }

                // A05: 从头下载时嗅探容器头魔数。Content-Type 可被伪造（错误页标成
                // video/mp4 仍会通过上面的类型过滤），魔数能拦住「把 HTML 当视频发布」。
                // 只在 base==0 时校验——续传拿到的首字节是文件中间数据，不是容器头。
                if (base == 0) {
                    byte[] head = new byte[16];
                    int hn = 0;
                    while (hn < head.length) {
                        int k = is.read(head, hn, head.length - hn);
                        if (k <= 0) break;
                        hn += k;
                    }
                    // HHZ.3 M2: 头部一个字节都读不到 = 空响应。旧实现 `if (hn > 0)`
                    // 直接跳过判断，最终把 0 字节文件发布成正式成品。
                    if (hn == 0) {
                        throw new IOException("响应正文为空，拒绝发布");
                    }
                    if (!looksLikeMedia(head, hn)) {
                        throw new IOException("响应内容不是媒体容器（前 " + hn + " 字节 "
                                + hexPrefix(head, hn) + "）");
                    }
                    fos.write(head, 0, hn);
                    total += hn;
                }

                while ((n = is.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    total += n;
                    if (j != null) {
                        long now = System.currentTimeMillis();
                        if (now - t0 >= 1000) {
                            long speed = (total - b0) * 1000 / Math.max(1, now - t0);
                            int pct = remote > 0 ? (int) (total * 100 / remote) : -1;
                            try {
                                jobPut(j, "size", total);
                                jobPut(j, "speed", speed);
                                if (pct >= 0) jobPut(j, "progress", Math.min(100, pct));
                            } catch (Exception ignored) {}
                            t0 = now; b0 = total;
                        }
                    }
                }
                fos.flush();
                if (j != null) {
                    try {
                        jobPut(j, "size", total);
                        if (remote > 0) jobPut(j, "progress", 100);
                    } catch (Exception ignored) {}
                }
                // A03: 先关闭句柄，再把完整新文件原子替换到目标位置
                if (restart) {
                    fos.close();
                    fos = null;
                    publishFile(target, out);
                    Log.i("CastList", "restart download published: " + out.getName() + " " + total + "B");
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
     * M1: 记录**实际落盘文件名**。
     * 旧记录没有 file 字段时回退到老规则 safeFilename(title)+".mp4"，保证升级瞬间
     * 面板/手机端不会突然显示「文件不存在」。
     */
    private static String recFileName(JSONObject r) {
        if (r == null) return "video.mp4";
        String f = r.optString("file", "");
        if (f != null && !f.isEmpty()) return new File(f).getName(); // getName 防路径穿越
        return safeFilename(r.optString("title", "video")) + ".mp4";
    }

    /** M1: 文件名分配锁——「读占用集合 → 选名 → 写回记录」必须是原子段，否则并发任务会选到同一个名字 */
    private final Object fileAllocLock = new Object();

    /**
     * M1: 为记录分配实际落盘文件名，并把结果写回记录。
     *
     * 规则：
     *  - 记录已有 file 字段 → 直接沿用（重试下载绝不换名、绝不覆盖别人）
     *  - 目标名未被任何其它记录占用 → 用 safeFilename(title)+".mp4"，conflict=false
     *  - 已被占用（同名不同片）→ 另存为「标题 (2).mp4」「(3)」…，conflict=true
     *
     * 判定用「其它记录的 file 字段」而不是内容哈希：Poller 本来就按 video_url 去重，
     * 所以标题同名而 URL 不同必然是两部不同的片，这个信号是白送的。
     * 序号名在磁盘上也不能已存在，避免覆盖手工拷入 / WebDAV 写入的文件。
     */
    private String allocFileName(final String id, final JSONObject rec) {
        String cur = rec.optString("file", "");
        if (cur != null && !cur.isEmpty()) return new File(cur).getName();
        String base = safeFilename(rec.optString("title", "video")) + ".mp4";
        String stem = base.substring(0, base.length() - 4);
        String cand;
        boolean conflict;
        synchronized (fileAllocLock) {
            Set<String> taken = new HashSet<String>();
            JSONArray all = store.all();
            for (int i = 0; i < all.length(); i++) {
                JSONObject r = all.optJSONObject(i);
                if (r == null) continue;
                if (String.valueOf(r.optInt("id")).equals(id)) continue;
                taken.add(recFileName(r));
            }
            if (!taken.contains(base)) {
                cand = base;
                conflict = false;
            } else {
                int n = 1;
                cand = base;
                while (taken.contains(cand) || new File(dlDir, cand).exists()) {
                    n++;
                    cand = stem + " (" + n + ").mp4";
                    if (n > 999) throw new IllegalStateException("同名文件过多，无法分配序号名");
                }
                conflict = true;
            }
            if (!store.setFile(id, cand, conflict)) {
                Log.w("CastList", "M1: file 字段落盘失败 #" + id + "，本次仍按 " + cand + " 下载");
            }
            if (conflict) {
                Log.w("CastList", "M1 同名冲突：记录 #" + id + " 另存为 " + cand + "（原名 " + base + " 已被占用）");
            }
        }
        return cand;
    }

    /**
     * M1: 启动时为旧记录补 file / conflict 字段。**只写字段，不移动、不删除任何磁盘文件。**
     *
     * 按 id 升序先到先得：同名的第一条记录认领 safeFilename(title)+".mp4"（哪怕磁盘上
     * 已有这个名字的遗留文件，也按老行为认领它），后续同名记录分配「标题 (2).mp4」并打
     * conflict 标记。这样历史遗留的「多条记录共用一个文件名」被拆开，但一个字节都不丢——
     * 被拆出去的记录只是显示「未下载」，可以重新下载到自己的新名字。
     */
    private void migrateFileFields() {
        try {
            synchronized (fileAllocLock) {
                JSONArray all = store.all();
                List<JSONObject> recs = new ArrayList<JSONObject>();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject r = all.optJSONObject(i);
                    if (r != null) recs.add(r);
                }
                Collections.sort(recs, new Comparator<JSONObject>() {
                    public int compare(JSONObject a, JSONObject b) {
                        return Integer.compare(a.optInt("id", 0), b.optInt("id", 0));
                    }
                });
                Set<String> taken = new HashSet<String>();
                List<String> ids = new ArrayList<String>();
                List<String> names = new ArrayList<String>();
                List<Boolean> confs = new ArrayList<Boolean>();
                for (JSONObject r : recs) {
                    String cur = r.optString("file", "");
                    if (cur != null && !cur.isEmpty()) {
                        taken.add(new File(cur).getName());
                        continue;
                    }
                    String base = safeFilename(r.optString("title", "video")) + ".mp4";
                    String stem = base.substring(0, base.length() - 4);
                    String cand = base;
                    boolean conflict = false;
                    if (taken.contains(base)) {
                        int n = 1;
                        // CR-15: 旧实现这里是 `if (n > 999) break;`，跳出后 cand 可能仍是
                        // 已占用名，紧接着 taken.add(cand) 就会让两条记录共用一个文件名——
                        // 正是 M1 要消灭的状态。改为与 allocFileName() 一致：找不到就跳过
                        // 这条记录（保持无 file 字段，下次启动再试），绝不写出重复名。
                        while (taken.contains(cand) || new File(dlDir, cand).exists()) {
                            n++;
                            cand = stem + " (" + n + ").mp4";
                            if (n > 999) { cand = null; break; }
                        }
                        if (cand == null) {
                            Log.w("CastList", "M1 迁移跳过 #" + r.optInt("id")
                                    + "：同名序号已用尽，保留无 file 字段待下次重试");
                            continue;
                        }
                        conflict = true;
                    }
                    taken.add(cand);
                    ids.add(String.valueOf(r.optInt("id")));
                    names.add(cand);
                    confs.add(Boolean.valueOf(conflict));
                }
                if (ids.isEmpty()) return;
                if (store.setFiles(ids, names, confs)) {
                    int c = 0;
                    for (Boolean b : confs) if (b.booleanValue()) c++;
                    Log.i("CastList", "M1 迁移完成：" + ids.size() + " 条记录补 file 字段，"
                            + c + " 条因同名被拆为另存");
                }
            }
        } catch (Exception e) {
            Log.w("CastList", "migrateFileFields: " + e.getMessage());
        }
    }

    /**
     * HHZ.3 D2: 收集「指向同一个文件」的全部记录 id。
     * 预览（/api/deletepreview）与提交（/api/deletefull）必须走**同一个**实现，
     * 否则两边算出的范围不一致，确认框就成了摆设。
     *
     * M1: 判定依据从「标题经 safeFilename 后同名」改为「记录的实际文件名相同」。
     * 同名但已另存为「标题 (2).mp4」的记录不再被牵连，级联范围回到「真正共享一个文件」。
     * @param titlesOut 可为 null；非 null 时顺带填入每条记录的原始标题
     */
    private List<String> collectCascadeIds(String fn, JSONArray titlesOut) {
        List<String> ids = new ArrayList<String>();
        JSONArray all = store.all();
        for (int i = 0; i < all.length(); i++) {
            JSONObject r = all.optJSONObject(i);
            if (r == null) continue;
            if (fn.equals(recFileName(r))) {
                ids.add(String.valueOf(r.optInt("id")));
                if (titlesOut != null) {
                    try { titlesOut.put(r.optString("title", "")); } catch (Exception ignored) {}
                }
            }
        }
        return ids;
    }

    /** HHZ.3 D2: 目标 id 集合的稳定签名（排序后拼接），用于预览与提交的绑定校验 */
    private static String cascadeSig(List<String> ids) {
        List<String> sorted = new ArrayList<String>(ids);
        Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(sorted.get(i));
        }
        return sb.toString();
    }

    /**
     * HHZ.3 M2: 发布前的最后一道闸门——空结果一律不发布。
     * 旧实现只要下载流程没抛异常就 publishFile()，于是一次 204 / 空响应 / 长度未知
     * 的短读就能把已有的有效成品替换成 0 字节文件，任务还显示「完成」。
     * 抛异常 → 任务转 error，正式文件保持原样。
     */
    private void requireNonEmpty(File f, long reported) throws IOException {
        if (reported <= 0 || !f.exists() || f.length() <= 0) {
            throw new IOException("下载结果为空（" + reported + " 字节），拒绝发布");
        }
    }

    /**
     * A02 安全网：清理某个正式文件名遗留的下载临时文件（<fname>.part.<id>）。
     * 下载改用带记录 id 的临时文件后，删除记录时应一并回收，避免孤儿占空间。
     *
     * HHZ.3 D3: 旧实现用 startsWith(fname + ".part.") 前缀匹配，会把
     * 「AuditSame.mp4.part.extra.mp4」这类**合法的正式影片**当成临时文件删掉
     * （实测 side_http=404）。这里改为精确匹配「<fname>.part.<纯数字 id>」，
     * 只有本服务自己生成的临时文件名才会被回收。
     */
    private void cleanupPartFiles(String fname) {
        try {
            File[] fs = dlDir.listFiles();
            if (fs == null) return;
            String prefix = fname + ".part.";
            for (File p : fs) {
                if (!p.isFile()) continue;
                String n = p.getName();
                if (!n.startsWith(prefix)) continue;
                // 后缀必须是纯数字 id（记录 id 或任务 id 都是数字），否则一律保留
                String suffix = n.substring(prefix.length());
                // A03 的整份重下临时文件是 <fname>.part.<id>.restart，一并回收
                if (suffix.endsWith(".restart")) {
                    suffix = suffix.substring(0, suffix.length() - ".restart".length());
                }
                if (suffix.isEmpty() || suffix.length() > 20) continue;
                boolean allDigits = true;
                for (int i = 0; i < suffix.length(); i++) {
                    char c = suffix.charAt(i);
                    if (c < '0' || c > '9') { allDigits = false; break; }
                }
                if (!allDigits) continue;
                if (p.delete()) Log.i("CastList", "cleaned part file: " + n);
            }
        } catch (Exception e) {
            Log.w("CastList", "cleanupPartFiles: " + e.getMessage());
        }
    }

    /**
     * CR-18: 判断一个文件名是否为本服务自己产生的**半成品/临时文件**。
     * 命中三类：<fname>.part.<纯数字 id>、<fname>.part.<id>.restart、<fname>.old。
     * 判定规则与 cleanupPartFiles() 保持一致（精确匹配 + 纯数字后缀），
     * 绝不用前缀匹配——否则「AuditSame.mp4.part.extra.mp4」这类合法影片会被误判。
     * 用途：WebDAV PROPFIND 列表过滤掉残片，避免客户端看到/拷贝无法播放的半截文件。
     */
    private static boolean isTransientFile(String name) {
        if (name == null || name.isEmpty()) return false;
        if (name.endsWith(".old")) return true;
        int idx = name.lastIndexOf(".part.");
        if (idx < 0) return false;
        String suffix = name.substring(idx + ".part.".length());
        if (suffix.endsWith(".restart")) {
            suffix = suffix.substring(0, suffix.length() - ".restart".length());
        }
        if (suffix.isEmpty() || suffix.length() > 20) return false;
        for (int i = 0; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /**
     * A03: 解析 Content-Range 响应头的起始偏移（形如 "bytes 65536-98303/98304"）。
     * 解析失败返回 -1，调用方据此拒绝续传。
     */
    private static long parseContentRangeStart(String cr) {
        if (cr == null) return -1;
        try {
            String s = cr.trim();
            int sp = s.indexOf(' ');
            if (sp >= 0) s = s.substring(sp + 1).trim();
            int dash = s.indexOf('-');
            if (dash <= 0) return -1;
            return Long.parseLong(s.substring(0, dash).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * A05: 判断前若干字节是否像媒体容器头。
     * 明确拒绝 HTML/XML（错误页被标成 video/mp4 的常见情形）；
     * 识别不了的格式一律放行，避免误伤合法源（容器头通过不等于整片可解码）。
     */
    private static boolean looksLikeMedia(byte[] h, int len) {
        if (len <= 0) return false;
        // 跳过前导空白后以 '<' 开头 → HTML / XML 错误页
        int i = 0;
        while (i < len && (h[i] == ' ' || h[i] == '\t' || h[i] == '\r' || h[i] == '\n')) i++;
        if (i < len && h[i] == '<') return false;
        if (len >= 4) {
            int b0 = h[0] & 0xFF, b1 = h[1] & 0xFF, b2 = h[2] & 0xFF, b3 = h[3] & 0xFF;
            if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) return true; // MKV / WebM
            if (b0 == 'F' && b1 == 'L' && b2 == 'V') return true;               // FLV
            if (b0 == 'O' && b1 == 'g' && b2 == 'g' && b3 == 'S') return true;   // Ogg
            if (b0 == 0x30 && b1 == 0x26 && b2 == 0xB2 && b3 == 0x75) return true; // ASF / WMV
            if (b0 == 0x47) return true;                                        // MPEG-TS
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0x01
                    && (b3 == 0xBA || b3 == 0xB3)) return true;                  // MPEG-PS / MPEG-1/2
        }
        if (len >= 8) {
            String box = new String(h, 4, 4, java.nio.charset.Charset.forName("ISO-8859-1"));
            if ("ftyp".equals(box) || "moov".equals(box) || "mdat".equals(box)
                    || "free".equals(box) || "skip".equals(box) || "wide".equals(box)
                    || "styp".equals(box)) return true;                          // MP4 / MOV / 3GP / fMP4
        }
        if (len >= 12) {
            String riff = new String(h, 0, 4, java.nio.charset.Charset.forName("ISO-8859-1"));
            String avi = new String(h, 8, 4, java.nio.charset.Charset.forName("ISO-8859-1"));
            if ("RIFF".equals(riff) && "AVI ".equals(avi)) return true;          // AVI
        }
        Log.i("CastList", "unknown container header, allow: " + hexPrefix(h, len));
        return true;
    }

    /** A05: 诊断用，把前若干字节转成十六进制串 */
    private static String hexPrefix(byte[] h, int len) {
        int n = Math.min(len, 8);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            int v = h[i] & 0xFF;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    /**
     * A02 / A06: 把下载完成的临时文件发布到正式位置（原子替换）。
     * Windows 上 renameTo 不覆盖已存在目标，因此先把旧成品挪成 .old，
     * 新文件改名失败时**恢复旧成品**——绝不允许出现「旧片已删、新片没到位」的空档。
     * @throws IOException 发布失败（此时旧成品保持原样可继续使用）
     */
    private void publishFile(File tmp, File target) throws IOException {
        if (tmp.renameTo(target)) return;
        File bak = new File(target.getPath() + ".old");
        if (bak.exists() && !bak.delete()) {
            throw new IOException("无法清理残留备份文件: " + bak.getName());
        }
        boolean movedAside = !target.exists() || target.renameTo(bak);
        if (!movedAside) throw new IOException("无法移开旧成品: " + target.getName());
        if (!tmp.renameTo(target)) {
            if (bak.exists() && !bak.renameTo(target)) {
                Log.e("CastList", "publishFile: 旧成品恢复失败! " + target.getName());
            }
            throw new IOException("发布下载文件失败: " + target.getName());
        }
        if (bak.exists() && !bak.delete()) {
            Log.w("CastList", "publishFile: 旧成品清理失败 " + bak.getName());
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
        // 复审 P2-9: out 本身已是 <fname>.part.<id>，旧实现再拼一层
        // <fname>.part.<id>.part.<taskId> —— 失败时留下双层后缀孤儿，
        // cleanupPartFiles()/isTransientFile() 都不认（后缀不再是纯数字）。
        // 直接复用 out，任务 id 已经在其名字里，仍满足并发隔离。
        File tmp = out;
        FileOutputStream fos = new FileOutputStream(tmp, false);
        long total = 0;
        long deadline = System.currentTimeMillis() + 15L * 60 * 1000; // 整体 15 分钟超时
        byte[] buf = new byte[65536];
        try {
            for (int i = 0; i < segs.size(); i++) {
                if (System.currentTimeMillis() > deadline) throw new IOException("HLS 下载超时(15分钟)");
                HttpURLConnection c = null;
                // 复审 P2-9: 分片失败重试 2 次（旧实现任一 5xx/超时就整体失败，
                // 长视频几乎必然踩到一次抖动）。重试必须先把本片已写入的字节从 total 扣掉。
                IOException lastErr = null;
                for (int attempt = 0; attempt <= 2; attempt++) {
                    long before = total;
                    try {
                        c = (HttpURLConnection) new URL(segs.get(i)).openConnection();
                        c.setConnectTimeout(12000);
                        c.setReadTimeout(20000);
                        c.setRequestProperty("User-Agent", "Mozilla/5.0");
                        int rc = c.getResponseCode();
                        if (rc >= 400) throw new IOException("分片 " + i + " HTTP " + rc);
                        // 复审 P2-9: 200 + HTML 错误页会被直接拼进视频，校验类型
                        String ct = c.getContentType();
                        if (ct != null) {
                            String cl = ct.toLowerCase(Locale.US);
                            int semi = cl.indexOf(';');
                            if (semi >= 0) cl = cl.substring(0, semi).trim();
                            if (cl.startsWith("text/") || cl.equals("application/json")
                                    || cl.endsWith("+xml") || cl.contains("mpegurl")) {
                                throw new IOException("分片 " + i + " 非媒体内容: " + ct);
                            }
                        }
                        InputStream is = c.getInputStream();
                        int n;
                        while ((n = is.read(buf)) > 0) { fos.write(buf, 0, n); total += n; }
                        is.close();
                        lastErr = null;
                        break;
                    } catch (IOException e) {
                        lastErr = e;
                        // 本片已写入的字节必须物理截断并回退文件指针，否则残片会污染输出、
                        // 且下一次写入从错误偏移继续。
                        fos.flush();
                        fos.getChannel().truncate(before);
                        fos.getChannel().position(before);
                        total = before;
                        if (attempt < 2) {
                            Log.w("CastList", "HLS 分片 " + i + " 第 " + (attempt + 1) + " 次失败: " + e.getMessage());
                            try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
                        }
                    } finally {
                        if (c != null) { c.disconnect(); c = null; }
                    }
                }
                if (lastErr != null) throw lastErr;
            }
        } finally {
            fos.close();
        }
        // A06: 旧实现「首次改名失败 → 删旧成品 → 二次改名不检查结果就 return total」，
        // 会造成旧片已删、新片没到位却仍报「完成」。改用 publishFile：
        // 失败时抛异常（任务标记 error），且旧成品要么完整保留、要么被完整替换。
        publishFile(tmp, out);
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
     * M1: 按记录的实际文件名（file 字段）反查，不再按标题反推。
     */
    private boolean isFavoriteFile(File f) {
        // v21: 复用预计算集合，避免每次遍历全部记录（旧实现 224×407 导致 /api/files 慢 14 秒）
        return favoriteFileNames().contains(f.getName());
    }

    /**
     * 空间预检：若可用空间 - 本次需要 < 预留阈值，淘汰已下载文件直到空间足够。
     * build 49 (R4): 收藏文件一律不清理（兑现 UI「收藏可防止自动清理」承诺）；
     * 删除前一刻重新复核收藏状态，堵住「生成名单→删除」之间的竞态窗口。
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
            List<File> plain = new ArrayList<File>();   // 未收藏：唯一可清理对象
            String excludePath = exclude == null ? "" : exclude.getAbsolutePath();
            Set<String> favAtList = favoriteFileNames(); // 名单生成时的收藏快照
            for (File f : fs) {
                if (!f.isFile() || f.getAbsolutePath().equals(excludePath)) continue;
                if (favAtList.contains(f.getName())) continue; // 收藏一律不进清理名单
                // 复审 P1-1: .part.<id> / .restart / .old 是恢复/回滚资产，不是成品；
                // 活动集合再做一道保险（即便命名规则将来变化也不会误删在途任务）。
                if (isTransientFile(f.getName()) || activePartFiles.contains(f.getName())) continue;
                plain.add(f);
            }
            Comparator<File> oldestFirst = new Comparator<File>() {
                public int compare(File a, File b) {
                    return Long.compare(a.lastModified(), b.lastModified());
                }
            };
            Collections.sort(plain, oldestFirst);

            // 删除前一刻重新取一次收藏快照：堵住「生成名单 → 实际删除」之间用户刚点收藏的竞态窗口。
            // 取整份快照一次（O(记录数)）而非逐文件 isFavoriteFile()（避免 N×M 性能退化）。
            Set<String> favBeforeDelete = favoriteFileNames();
            for (File f : plain) {
                if (avail - required >= RESERVE_BYTES) break;
                if (favBeforeDelete.contains(f.getName())) {
                    Log.i("CastList", "space cleanup skip (favorited meanwhile): " + f.getName());
                    continue;
                }
                long sz = f.length();
                if (f.delete()) {
                    avail += sz;
                    Log.i("CastList", "space cleanup deleted [non-favorite]: " + f.getName() + " " + sz + "B");
                }
            }
            if (avail - required < RESERVE_BYTES) {
                Log.w("CastList", "still low space: no more reclaimable files (favorites kept)");
            }
        } catch (Exception e) {
            Log.w("CastList", "ensureSpace: " + e.getMessage());
        }
    }

    /** 单个 HTTP 连接的处理器 */
    private class Handler implements Runnable {
        private final Socket socket;
        /** 复审 P2-1: HEAD 只发响应头，不写正文（serveFile/sendJson/sendBytes 共用） */
        private boolean headOnly = false;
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
                // build 51 (R5): 有界读行，超限抛专用异常 → run() 回 431
                if (buf.size() > MAX_LINE_BYTES) {
                    throw new LineTooLongException("request line/header exceeds "
                            + MAX_LINE_BYTES + " bytes");
                }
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
                headOnly = "HEAD".equals(method);
                String target = parts[1];

                // 读取请求头，保存 Range / Content-Length 等字段
                // CR-12: 旧实现只限单行 16KB，header 行数与累计字节无上限，
                // 构造大量不同名字的 header 可让 headers map 无限增长（内存耗尽型请求）。
                // 这里加行数与累计字节双上限，超限回 431。
                headers.clear();
                int headerLines = 0;
                long headerBytes = 0;
                boolean headerTooMany = false;
                while ((line = readLineBytes(in)) != null && !line.isEmpty()) {
                    headerLines++;
                    headerBytes += line.length();
                    if (headerLines > MAX_HEADER_LINES || headerBytes > MAX_HEADER_BYTES) {
                        headerTooMany = true;
                        break;
                    }
                    fillHeaders(line);
                }
                if (headerTooMany) {
                    send("HTTP/1.1 431 Request Header Fields Too Large\r\n"
                            + "Content-Type: text/plain; charset=utf-8\r\n"
                            + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                    // CR-12: 必须把剩余请求字节读空再关，否则内核因接收缓冲区仍有未读数据
                    // 直接发 RST，客户端收不到 431（实测只会看到连接被重置）。
                    drainRequest(in);
                    return;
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

                if ("GET".equals(method)) {
                    routeGet(path, query);
                } else if ("HEAD".equals(method)) {
                    // A07 最小修法：HEAD 必须保持只读。旧实现让 HEAD 与 GET 一起进 routeGet，
                    // 于是预取 / 扫描器 / 链接检查器发一个 HEAD 就能改收藏、删记录、开调试。
                    // 写接口一律 405 拒绝（GET 才是写入口，协议不变），只读路径照常响应。
                    if (isWriteApi(path)) {
                        Log.w("CastList", "HEAD rejected on write api: " + path);
                        send("HTTP/1.1 405 Method Not Allowed\r\nAllow: GET\r\n"
                                + "Content-Type: text/plain; charset=utf-8\r\n"
                                + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                    } else {
                        routeGet(path, query);
                    }
                } else if ("OPTIONS".equals(method) || "PROPFIND".equals(method)) {
                    // v22: WebDAV —— Windows 资源管理器映射网络驱动器用
                    routeWebDav(method, path);
                } else if ("POST".equals(method)) {
                    // v27: 电脑上传 APK 到电视果
                    routePost(path, query, in);
                } else {
                    send("HTTP/1.1 405 Method Not Allowed\r\nAllow: GET, HEAD, OPTIONS, PROPFIND, POST\r\nContent-Length: 0\r\n\r\n");
                }
            } catch (LineTooLongException e) {
                // build 51 (R5): 请求行/头过长 → 431（与审查对象一致的错误语义，但不改 GET 协议）
                Log.w("CastList", "handler 431: " + e.getMessage());
                try {
                    send("HTTP/1.1 431 Request Header Fields Too Large\r\n"
                            + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                } catch (Exception ignored) {}
            } catch (Exception e) {
                Log.w("CastList", "handler: " + e.getMessage());
            } finally {
                try { socket.close(); } catch (Exception ignored) {}
            }
        }

        private void routeGet(String path, String query) throws IOException {
            if (path.equals("/api/jobs")) {
                // build 61: 主页下载进度专用轻量接口，避免每秒拉取完整记录列表。
                // build 65: 必须构造 JSONObject；jobs 是 Map，直接 toString() 会得到 {41={...}} 非法 JSON，前端 r.json() 必然失败。
                JSONObject out = new JSONObject();
                try {
                    for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
                        // CR-06: 必须放快照而非活对象——out.toString() 会遍历它，
                        // 与下载线程的写入并发时可能读到中间态甚至 CME。
                        out.put(e.getKey(), jobSnapshot(e.getValue()));
                    }
                } catch (Exception ignored) {}
                sendJson(out.toString());
            } else if (path.equals("/api/list")) {
                JSONObject js = new JSONObject();
                try {
                    js.put("records", store.all());
                    JSONObject jjobs = new JSONObject();
                    for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
                        jjobs.put(e.getKey(), jobSnapshot(e.getValue())); // CR-06: 快照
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
                if (cur != null && "downloading".equals(jobStatus(cur))) { // CR-06: 同步读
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

            } else if (path.equals("/api/deletepreview")) {
                // A02 安全网：删除前预览连带范围。**只读**——不校验 uuid、不改任何状态，
                // 供前端确认框明确列出「将被一起删掉的同名记录」，避免删一条连带删掉其他影片
                // 而用户毫不知情。同名判定与 /api/deletefull 完全一致。
                // HHZ.3 D2: 额外回传目标 id 集合的签名 sig，提交时必须原样带回，
                // 服务端重新计算后不一致就整次拒绝——杜绝「确认框显示 1 条、实际删 2 条」。
                String id = param(query, "id");
                JSONObject rec = store.find(id);
                if (rec == null) {
                    sendJson("{\"ok\":false,\"msg\":\"记录不存在\"}");
                    return;
                }
                String fn = recFileName(rec);
                JSONArray titles = new JSONArray();
                List<String> ids = collectCascadeIds(fn, titles);
                File pf = new File(dlDir, new File(fn).getName());
                sendJson("{\"ok\":true,\"cascadeCount\":" + ids.size()
                        + ",\"cascadeTitles\":" + titles.toString()
                        + ",\"sig\":" + JSONObject.quote(cascadeSig(ids))
                        + ",\"file\":" + JSONObject.quote(fn)
                        + ",\"fileExists\":" + pf.exists() + "}");

            } else if (path.equals("/api/deletefull")) {
                // v31: 完整删除（级联）—— 删下载文件 + 所有指向该文件的播放历史记录。
                // M1: 关联依据是记录的实际文件名（file 字段）。同名但已另存为「标题 (2).mp4」
                // 的记录不会被牵连，级联范围只覆盖真正共享同一个文件的记录。
                String id = param(query, "id");
                JSONObject rec = store.find(id);
                if (rec == null) {
                    sendJson("{\"ok\":false,\"msg\":\"记录不存在\"}");
                    return;
                }
                // build 50 (R1): 删除请求必须带目标记录的 uuid。
                // 旧列表缓存的 id 在「删最大 id → 重启 → 新记录复用该 id」后会指向新片，
                // 此时 rec.uuid 与请求 uuid 必然不符 → 拒绝且要求刷新，杜绝误删新视频。
                // 409 语义放在 JSON body 的 code 字段（API 统一 HTTP 200 + JSON 约定），双端读 body 判断。
                String reqUuid = param(query, "uuid");
                String recUuid = rec.optString("uuid", "");
                if (recUuid.isEmpty() || !recUuid.equals(reqUuid)) {
                    sendJson("{\"ok\":false,\"code\":409,\"needRefresh\":true,"
                            + "\"msg\":\"列表已更新，请刷新后重试（避免误删新视频）\"}");
                    return;
                }
                String fn = recFileName(rec);
                File f = new File(dlDir, new File(fn).getName()); // getName 防路径穿越

                // 遍历全部记录，收集所有指向同一文件的 id（标题经 safeFilename 后同名即视为同一文件）
                // A02 安全网：同名不同片会命中同一文件名，这里把连带范围（id + 标题）回传前端，
                // 由确认框明确列出，避免「删一条却连带删掉其他影片」而用户毫不知情。
                JSONArray cascadeTitles = new JSONArray();
                List<String> ids = collectCascadeIds(fn, cascadeTitles);

                // HHZ.3 D2: 预览与提交必须绑定。确认框里看到的目标集合，
                // 到真正提交时可能已经变了（确认期间又投了同名新片）。
                // 旧实现只校验入口记录的 uuid，无法约束服务端重新扫描出来的整组记录，
                // 实测「预览 1 条 → 提交删 2 条」。
                // 带 sig 时重新计算当前集合签名，不一致就整次拒绝、要求重新确认。
                // 不带 sig（手机端旧调用）保持原行为，向后兼容。
                String expectSig = param(query, "sig");
                if (!expectSig.isEmpty() && !expectSig.equals(cascadeSig(ids))) {
                    sendJson("{\"ok\":false,\"code\":409,\"needRefresh\":true,"
                            + "\"msg\":\"删除范围已变化，请重新确认后再删除\"}");
                    return;
                }
                // A04: deleteIds 落盘失败时已整体回滚并返回 0，不再用「全局 revision 差值」
                // 判定（并发时别的写操作也会让 revision 增长，会把失败误判成成功）。
                int deleted = store.deleteIds(ids);
                boolean recordCommitted = deleted > 0;
                boolean fileDeleted = false;
                if (recordCommitted) {
                    for (String rid : ids) jobs.remove(rid); // 清内存态任务
                    fileDeleted = !f.exists() || (f.isFile() && f.delete());
                    // A02 安全网：顺手清掉本文件名遗留的下载临时文件，避免孤儿占空间
                    cleanupPartFiles(fn);
                }
                // 部分成功明确告知，前端据此提示（msg 是硬编码常量，JSON 安全）
                String msg = !recordCommitted ? "记录删除失败，文件已保留，请重试"
                        : (!fileDeleted ? "记录已删除，文件残留，请到管理页删除" : "");
                sendJson("{\"ok\":" + (recordCommitted && fileDeleted)
                        + ",\"fileDeleted\":" + fileDeleted
                        + ",\"deletedCount\":" + deleted
                        + ",\"cascadeCount\":" + ids.size()
                        + ",\"cascadeTitles\":" + cascadeTitles.toString()
                        + ",\"recordDeleted\":" + recordCommitted
                        + ",\"msg\":" + JSONObject.quote(msg) + "}");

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
                    String fn = recFileName(r);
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
                // HHZ.3 D1: 必须取**原始未解码**参数再逐项解码一次。
                // 旧实现用 param()（内部已 urlDecode 一次）后再逐项 urlDecode，等于解码两次：
                // 前端 encodeURIComponent("A+B.mp4") = "A%2BB.mp4" → 第一次解码得 "A+B.mp4"
                // → 第二次解码把 "+" 变空格 → 实际删掉的是 "A B.mp4"（未选中的文件）。
                // 同理文件名里的 "%xx" 字面量会被二次解释。
                String names = rawParam(query, "names");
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
                serveEvents("1".equals(param(query, "light")));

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

            } else if (path.equals("/ui/panel.css")) {
                // UI-4: 公共样式表
                serveAsset("ui/panel.css", "text/css; charset=utf-8");
            } else if (path.equals("/ui/panel.js")) {
                // UI-4: 公共 JS（GET 协议函数体）
                serveAsset("ui/panel.js", "application/javascript; charset=utf-8");
            } else if (path.equals("/api/theme")) {
                sendJson("{\"ok\":true,\"vars\":" + themeVarsJson() + "}");
            } else if (path.equals("/api/settheme")) {
                // 外观设置：白名单变量 + 6 位 hex 校验，避免 CSS 注入
                if ("1".equals(param(query, "reset"))) {
                    themePrefs().edit().remove("vars").apply();
                    sendJson("{\"ok\":true,\"msg\":\"已恢复默认配色\"}");
                } else {
                    String raw = param(query, "vars");
                    JSONObject out = new JSONObject();
                    try {
                        if (raw.length() > 2000) throw new IllegalArgumentException("too long");
                        JSONObject in = new JSONObject(raw);
                        Iterator<String> it = in.keys();
                        int n = 0;
                        while (it.hasNext()) {
                            String k = it.next();
                            String v = in.optString(k, "");
                            if (!THEME_KEYS.contains(k) || !v.matches("#[0-9a-fA-F]{6}"))
                                throw new IllegalArgumentException("bad value");
                            if (++n > 20) throw new IllegalArgumentException("too many");
                            out.put(k, v);
                        }
                    } catch (Exception e) {
                        sendJson("{\"ok\":false,\"msg\":\"主题参数不合法\"}");
                        return;
                    }
                    themePrefs().edit().putString("vars", out.toString()).apply();
                    sendJson("{\"ok\":true}");
                }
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
            // 复审 P3-5: installApk 已把字节复制进 PackageInstaller session，
            // 源缓存 upload.apk（最大 500MB）不再需要，立刻删掉避免长期占用 cache 分区。
            if (!tmp.delete()) Log.w("CastList", "upload.apk 清理失败，下次启动可再试");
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
        private void serveEvents(boolean light) throws IOException {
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
                    // 收藏/管理页只需要“数据变了”的信号，不传输主页卡片 HTML，避免每次更新都白跑 20KB+ 渲染。
                    String data = light ? "1" : listBodyHtml().replace("\n", "");
                    os.write(("event: update\ndata: " + data + "\n\n").getBytes("UTF-8"));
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
                // CR-06: 同步读，且不分配快照对象（指纹每秒每连接调用一次）
                sb.append(",j").append(e.getKey()).append("=").append(jobStatus(e.getValue()));
            }
            // build 57: freeBytes() 会随系统日志/缓存每秒波动，若放进指纹会让三页无数据变化也反复重绘；
            // 收藏变化已包含在 Store.revision() 中，无需再 O(N) 统计 favoriteCount()。
            sb.append(",f=").append(fileCount());
            sb.append(",resume=").append(store.isResumeOnBoot()); // v16: 开关变化也触发 SSE 同步多标签页
            // v18: 只把"重试中"这种低频状态变化纳入指纹（避免每秒网速变化都重绘主页 DOM）。
            //      实时进度/网速由设备状态页自己每 2 秒轮询 /api/list 获取，不依赖 SSE。
            for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
                sb.append(",r").append(e.getKey()).append("=")
                  .append(jobRetrying(e.getValue())); // CR-06: 同步读
            }
            return sb.toString();
        }

        /** 边下边放播放页：HTML5 video 走 /file/xxx?inline=1，支持拖动进度条（Range）
         *  UI-3 build 55: 仿 1.1 play.html 增强——返回链接 / eyebrow / 大标题 / playsinline+preload /
         *  状态提示（播放失败 notice）/ 下载+复制播放地址按钮组 / readonly 直链输入框（focus 全选、复制降级）。
         *  红线：我们全是 mp4，TYPE 恒 MP4；esc(name) / urlEncode(name) 保留；接口/协议/DOM 结构不动。 */
        /** UI-4: 播放页在 assets/ui/play.html；title 仍必须 esc（name 来自 URL 路径）。 */
        private void servePlayPage(String name) throws IOException {
            String enc = urlEncode(name);
            String streamUrl = "http://" + localIp() + ":" + PORT + "/file/" + enc;
            String body = render("ui/play.html", uiMap(
                    "NAME", esc(name),
                    "ENC", enc,
                    "STREAM_URL_JS", JSONObject.quote(streamUrl)));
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
                    if (seg[0].isEmpty()) {
                        // CR-16: RFC 7233 suffix range「bytes=-500」= 最后 500 字节。
                        // 旧实现 Long.parseLong("") 抛异常 → catch 回退 200 全量，白白浪费带宽
                        // （播放器探测尾部 moov 时正好会发这种请求）。
                        if (seg.length < 2 || seg[1].isEmpty()) throw new IllegalArgumentException("bad range");
                        long suffix = Long.parseLong(seg[1]);
                        if (suffix <= 0) {
                            send("HTTP/1.1 416 Range Not Satisfiable\r\n"
                                    + "Content-Range: bytes */" + size + "\r\n"
                                    + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                            return;
                        }
                        start = (suffix >= size) ? 0 : size - suffix;
                        end = size - 1;
                    } else {
                        start = Long.parseLong(seg[0]);
                        if (seg.length > 1 && !seg[1].isEmpty()) end = Long.parseLong(seg[1]);
                        if (end >= size) end = size - 1;
                    }
                    // HHZ.3: 必须先校验区间再写响应头。
                    // 旧实现不校验，bytes=70000-（文件 65536）会算出
                    // length = 65535 - 70000 + 1 = -4464，发出 "Content-Length: -4464"
                    // 的 206 响应（实测 ranges.json）。不可满足时应返回 416 + 完整长度。
                    if (start < 0 || start >= size || end < start) {
                        send("HTTP/1.1 416 Range Not Satisfiable\r\n"
                                + "Content-Range: bytes */" + size + "\r\n"
                                + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                        return;
                    }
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
            if (headOnly) return; // 复审 P2-1: HEAD /file/xxx 返回头（含正确 Content-Length/Range），不传正文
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
                    || path.equals("/api/uploadmobile") || path.equals("/api/resetmobile")
                    || path.equals("/api/settheme");
        }

        /**
         * 判断是否为跨站请求。规则：
         * - Sec-Fetch-Site: cross-site / same-site → 拦（现代浏览器）
         * - Origin 存在且与 Host 不一致 → 拦
         * - 两者都没有（手机 App / curl / 老浏览器 / DLNA）→ 放行，保持零配置兼容
         *
         * CR-02（部分接受）：Origin 比较从「只比 host」收紧为「比协议 + host + 端口」。
         * 旧实现把同 host 不同端口的页面也当同源，例如本机另一个端口上的页面可以
         * 直接打这些写接口。这里补上协议与端口；**不放行规则保持不变**——
         * 「无 Sec-Fetch-Site 且无 Origin」仍然放行，否则手机 App / curl / DLNA /
         * WebDAV 的零配置链路会全断（那是 CR-02 建议里我们明确不采纳的一半）。
         */
        /**
         * 复审 P1-3（部分接受）：Host 白名单，挡 DNS Rebinding。
         * 攻击场景：evil.example 解析到电视果内网 IP，浏览器访问 http://evil.example:18090，
         * Origin 与 Host 都是 evil.example:18090，旧的 Origin==Host 检查放行，
         * <img>/<script> 就能触发 GET 写接口。这里要求 Host 必须是本机某个网卡 IP
         * （或 localhost）且端口为 18090。只在写接口调用，读接口/静态资源/页面照常；
         * 无 Host（HTTP/1.0 老客户端）仍放行，保持零配置兼容。
         * 未接受：鉴权/token、写接口改 POST——与既定禁区冲突。
         */
        private boolean hostIsForeign() {
            String host = headers.get("host");
            if (host == null || host.isEmpty()) return false; // 无 Host 头 → 放行（老客户端）
            String h = host.trim().toLowerCase(Locale.US);
            int colon = h.lastIndexOf(':');
            if (colon > 0) {
                String portPart = h.substring(colon + 1);
                try { if (Integer.parseInt(portPart) != PORT) return true; }
                catch (NumberFormatException nfe) { return true; }
                h = h.substring(0, colon);
            }
            if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1); // IPv6
            if ("localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h)) return false;
            try {
                java.util.Enumeration<java.net.NetworkInterface> ifs =
                        java.net.NetworkInterface.getNetworkInterfaces();
                while (ifs.hasMoreElements()) {
                    java.net.NetworkInterface ni = ifs.nextElement();
                    java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        java.net.InetAddress a = addrs.nextElement();
                        if (a.getHostAddress().equals(h)) return false;
                    }
                }
            } catch (Exception ignored) {}
            return true;
        }

        private boolean csrfBlocked() {
            if (hostIsForeign()) return true; // P1-3: DNS Rebinding 防线
            String site = headers.get("sec-fetch-site");
            if (site != null && ("cross-site".equalsIgnoreCase(site)
                    || "same-site".equalsIgnoreCase(site))) return true;
            String origin = headers.get("origin");
            String host = headers.get("host");
            if (origin != null && !origin.isEmpty() && host != null && !host.isEmpty()) {
                try {
                    URL ou = new URL(origin);
                    String oh = ou.getHost().toLowerCase(Locale.US);
                    // Host 头可能带端口（"192.168.1.5:18090"）也可能不带
                    String hh = host.split(":")[0].toLowerCase(Locale.US);
                    if (!oh.equals(hh)) return true;
                    // 端口：Origin 缺省按协议默认端口（http=80 / https=443），
                    // Host 缺省端口则视为 80（浏览器访问 18090 时一定带端口）。
                    int op = ou.getPort() != -1 ? ou.getPort()
                            : ("https".equalsIgnoreCase(ou.getProtocol()) ? 443 : 80);
                    int hp = 80;
                    int colon = host.lastIndexOf(':');
                    if (colon > 0) {
                        try { hp = Integer.parseInt(host.substring(colon + 1).trim()); }
                        catch (NumberFormatException nfe) { return true; }
                    }
                    if (op != hp) return true;
                    // 协议：本服务只跑明文 HTTP，https 的同 host 页面也视为跨站
                    if (!"http".equalsIgnoreCase(ou.getProtocol())) return true;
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

        /**
         * CR-12: 提前终止请求处理前把剩余字节读空（上限 256KB / 300ms），
         * 避免 close 时内核对未读数据发 RST，导致客户端收不到已写出的响应。
         */
        private void drainRequest(InputStream in) {
            try {
                socket.setSoTimeout(300);
                byte[] buf = new byte[4096];
                int total = 0;
                while (total < 256 * 1024) {
                    int n = in.read(buf);
                    if (n <= 0) break;
                    total += n;
                }
            } catch (Exception ignored) {}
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
            if (!headOnly) os.write(data); // 复审 P2-1: HEAD 保留 Content-Length，只省正文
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
            if (!headOnly) os.write(data); // 复审 P2-1: HEAD /mobile.apk 只发头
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

        /**
         * GET /mobile.apk：优先外置覆盖，其次 assets 内置。
         * 复审 P2-5: 旧实现 readAll()/readAsset() 把整个 APK（可达数十 MB）读进 byte[]，
         * 多台手机同时扫码会各分配一份，电视果内存紧张时 OOM。改成流式复制。
         */
        private void serveMobileApk() throws IOException {
            File ov = mobileOverride();
            final String disp = "Content-Disposition: attachment; filename=\"tvguo-castlist-mobile.apk\"\r\n";
            final String ctype = "application/vnd.android.package-archive";
            if (ov.isFile() && ov.length() > 0) {
                streamFile(ov, ctype, disp);
                return;
            }
            // assets 里的包通常被 aapt 压缩，openFd() 会抛异常（实测 404）；
            // 内置包只有几十 KB，整包读入内存无 OOM 风险。真正需要流式的是上面的
            // 外置覆盖包（可达 100MB）。这里保留 readAsset 保证功能正确。
            byte[] data = readAsset("mobile.apk");
            if (data == null || data.length == 0) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            sendBytes(data, ctype, disp);
        }

        /** 流式输出一个本地文件（Content-Length 精确，正文边读边写） */
        private void streamFile(File f, String ctype, String extra) throws IOException {
            InputStream is = new FileInputStream(f);
            try { streamBody(is, f.length(), ctype, extra); }
            finally { is.close(); }
        }

        /** 流式输出输入流：先写响应头，再按 64KB 缓冲复制；HEAD 只发头 */
        private void streamBody(InputStream is, long length, String ctype, String extra) throws IOException {
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 200 OK\r\n");
            head.append("Content-Type: ").append(ctype).append("\r\n");
            head.append("Content-Length: ").append(length).append("\r\n");
            head.append("Cache-Control: no-cache\r\n");
            if (extra != null) head.append(extra);
            head.append("Connection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("UTF-8"));
            if (headOnly) return;
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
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
                // CR-18: 过滤掉 .part.<id> / .part.<id>.restart / .old 这类半成品，
                // 否则 WebDAV 客户端会看到并尝试拷贝根本播不了的残片。
                if (fs != null) for (File f : fs) {
                    if (!f.isFile()) continue;
                    if (isTransientFile(f.getName())) continue;
                    list.add(f);
                }
                Collections.sort(list, new Comparator<File>() {
                    public int compare(File a, File b) { return a.getName().compareToIgnoreCase(b.getName()); }
                });
                for (File f : list) {
                    // 复审 P2-4: URLEncoder 把空格编成 '+'，但 URL 路径里 '+' 是字面加号；
                    // 「标题 (2).mp4」会让 Windows 资源管理器请求错误路径。Content-Disposition
                    // 已做同样替换，这里补上。
                    String enc = urlEncode(f.getName()).replace("+", "%20");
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
        /** UI-4 build 69: 公共布局改由 assets/ui/layout.html 渲染；CSS/JS 外链，head 只加载一次。 */
        private String page(String title, String body) {
            return render("ui/layout.html", uiMap(
                    "TITLE", title,
                    "THEME_VARS", themeVarsCss(),
                    "THEME_JSON", themeVarsJson(),
                    "BUILD", BUILD_TAG,
                    "BODY", body));
        }

        /** UI-4: 读取并缓存 assets/ui/ 模板（只读取打包进 APK 的固定模板，不开放任意文件） */
        private String template(String name) {
            String s = UI_CACHE.get(name);
            if (s == null) {
                byte[] b = readAsset(name);
                if (b == null) return "";
                try { s = new String(b, "UTF-8"); } catch (Exception e) { return ""; }
                UI_CACHE.put(name, s);
            }
            return s;
        }

        /** UI-4: 一次性替换 {{KEY}}；注入内容不会被二次解析 */
        private String render(String name, Map<String, String> vals) {
            String t = template(name);
            Matcher m = UI_TOKEN.matcher(t);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String v = vals == null ? null : vals.get(m.group(1));
                m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : v));
            }
            m.appendTail(sb);
            return sb.toString();
        }

        private Map<String, String> uiMap(String... kv) {
            Map<String, String> m = new HashMap<>();
            for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
            return m;
        }

        /** 外观设置：SharedPreferences 持久化；值经白名单 + 6 位 hex 校验，避免 CSS 注入 */
        private android.content.SharedPreferences themePrefs() {
            return ctx.getSharedPreferences("ui_theme", Context.MODE_PRIVATE);
        }
        private JSONObject themeVars() {
            String sp = themePrefs().getString("vars", "");
            try { return new JSONObject(sp); } catch (Exception e) { return new JSONObject(); }
        }
        private String themeVarsCss() {
            JSONObject o = themeVars();
            StringBuilder sb = new StringBuilder(":root{");
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (!THEME_KEYS.contains(k)) continue;
                String v = o.optString(k, "");
                if (!v.matches("#[0-9a-fA-F]{6}")) continue;
                sb.append(k).append(':').append(v).append(';');
            }
            return sb.append('}').toString();
        }
        private String themeVarsJson() {
            // CR-05: 旧实现直接 o.toString()，是全工程唯一「原样信任存储内容」的输出通道。
            // layout.html 里它被写进 <script>window.__themeVars={{THEME_JSON}}</script>，
            // 一旦 SharedPreferences 因旧版本残留 / 同签名组件 / adb 改动而含 "</script>"，
            // 就会在每个页面执行。这里与 themeVarsCss() 用同一套白名单 + 6 位 hex 过滤，
            // 再逐值走 JSONObject.quote()，把 < > & U+2028/U+2029 全部转义掉。
            JSONObject o = themeVars();
            JSONObject safe = new JSONObject();
            try {
                Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (!THEME_KEYS.contains(k)) continue;
                    String v = o.optString(k, "");
                    if (!v.matches("#[0-9a-fA-F]{6}")) continue;
                    safe.put(k, v);
                }
            } catch (Exception ignored) {}
            if (safe.length() == 0) return "{}";
            // 再做一层 JSON 上下文转义：即便将来放宽了上面的校验，也不会 break out of <script>。
            // 注意：不能在源码里直接写 "\\u003c"——Java 的 Unicode 转义预处理会把
            // 第二个反斜杠 + u003c 当成转义序列，编译成 "\<" 直接报错。统一用 char 拼。
            final String BS = String.valueOf((char) 92);
            return safe.toString()
                    .replace("<", BS + "u003c")
                    .replace(">", BS + "u003e")
                    .replace("&", BS + "u0026")
                    .replace(String.valueOf((char) 0x2028), BS + "u2028")
                    .replace(String.valueOf((char) 0x2029), BS + "u2029");
        }

        /** 首屏 HTML：顶部一个合并提示块 + 可变内容 + 尾部二维码卡片 + 页脚 + EventSource 客户端脚本 */
        /** UI-4: 主页提示 bar / 二维码卡片 / 页脚 / 专用脚本在 assets/ui/index.html、mobile.html。 */
        private String listHtml() {
            String mobileCard = render("ui/mobile.html", uiMap(
                    "MOBILE_URL", esc("http://" + localIp() + ":" + PORT + "/mobile.apk")));
            return render("ui/index.html", uiMap(
                    "LIST_BODY", listBodyHtml(),
                    "MOBILE_CARD", mobileCard,
                    "DL_DIR", esc(dlDir.getAbsolutePath())));
        }

        /** build 61: 主页行内下载进度；首屏直接输出当前值，随后由轻量 /api/jobs 更新。 */
        private String downloadProgressHtml(String id, JSONObject job) {
            if (job == null) return "";
            int pct = job.optInt("progress", -1);
            long size = job.optLong("size", 0), total = job.optLong("total", 0);
            long speed = job.optLong("speed", 0);
            boolean known = pct >= 0 && total > 0;
            String value = known ? pct + "%" : "正在下载";
            String detail = fmtSize(size) + (total > 0 ? " / " + fmtSize(total) : "")
                    + (speed > 0 ? " · " + fmtSize(speed) + "/s" : "");
            return "<div class=\"clip-download" + (known ? "" : " indeterminate") + "\" data-job=\""
                    + esc(id) + "\" role=\"progressbar\" aria-label=\"下载进度\""
                    + (known ? " aria-valuemin=\"0\" aria-valuemax=\"100\" aria-valuenow=\"" + pct + "\""
                            + " aria-valuetext=\"" + value + "\"" : "")
                    + "><div class=\"track\"><div class=\"fill\" style=\"width:"
                    + (known ? Math.max(0, Math.min(100, pct)) : 35) + "%\"></div></div>"
                    + "<span class=\"dl-detail\">" + esc(value + " · " + detail) + "</span></div>";
        }

        /** UI-2 build 56：主页卡片流 + 搜索 + 可分页开关；首屏与 SSE 推送共用，静态提示/二维码仍在 dyn 外。build 65 删 eyebrow/大标题，build 67 删 intro，build 68 删「全部投屏」标题行并把导出 JSON 移到工具行。 */
        private String listBodyHtml() {
            JSONArray arr = store.all();
            StringBuilder cards = new StringBuilder();
            for (int i = arr.length() - 1; i >= 0; i--) {
                JSONObject r = arr.optJSONObject(i);
                if (r == null) continue;
                String id = String.valueOf(r.optInt("id"));
                String rawTitle = r.optString("title", "video");
                String title = esc(rawTitle);
                if (title.isEmpty()) title = "(无标题)";
                String site = esc(r.optString("site_id", ""));
                String date = esc(r.optString("record_date", ""));
                String dur = r.optString("duration", "");
                JSONObject job = jobSnapshot(jobs.get(id)); // CR-06: 快照，避免渲染时并发写
                String st = job == null ? "" : job.optString("status", "");
                File saved = new File(dlDir, recFileName(r)); // M1: 实际文件名
                boolean hasFile = saved.isFile() && saved.length() > 0;
                String actions;
                String state;
                if ("downloading".equals(st)) {
                    actions = downloadProgressHtml(id, job);
                    state = "下载中";
                } else if ("done".equals(st) || hasFile) {
                    String fn = "done".equals(st) ? job.optString("file", "") : saved.getName();
                    long size = "done".equals(st) ? job.optLong("size") : saved.length();
                    actions = "<a class=\"btn\" href=\"/play/" + urlEncode(fn) + "\">▶ 电脑播放</a> "
                            + "<a class=\"btn tv\" href=\"/api/playontv?name=" + urlEncode(fn)
                            + "\" onclick=\"return tvPlay(this)\">📺 电视播放</a> "
                            + "<a class=\"btn\" href=\"/file/" + urlEncode(fn) + "\">⬇ 下载</a> "
                            + "<a class=\"btn del\" href=\"/api/deletefull?id=" + id
                            + "&uuid=" + urlEncode(r.optString("uuid", ""))
                            + "\" onclick=\"return delFull(this)\">✕ 删除</a>";
                    state = "已保存 · " + fmtSize(size);
                } else if ("error".equals(st)) {
                    actions = "<a class=\"btn\" href=\"/api/download?id=" + id + "\">重试</a>"
                            + "<span class=\"st\">" + esc(job.optString("msg", "")) + "</span>";
                    state = "下载失败";
                } else {
                    actions = "<a class=\"btn\" href=\"/api/download?id=" + id + "\">下载</a>";
                    state = "未下载";
                }
                if (!dur.isEmpty()) state += " · " + dur;
                // M1: 同名不同片被另存时明确标出，文件名旁可见，不靠通知
                if (r.optBoolean("conflict", false)) {
                    state = "⚠️ 同名另存为 " + esc(recFileName(r)) + " · " + state;
                }
                boolean faved = r.optBoolean("favorite", false);
                String favBtn = "<a class=\"btn fav" + (faved ? " on" : "") + "\" "
                        + "href=\"/api/favorite?id=" + id + "&on=" + (faved ? 0 : 1)
                        + "\" onclick=\"return favToggle(this)\" title=\"收藏的视频不会被自动清理\">"
                        + (faved ? "★ 已收藏" : "☆ 收藏") + "</a>";
                String searchText = esc(rawTitle + " " + r.optString("site_id", "") + " "
                        + r.optString("record_date", "") + " " + id);
                cards.append("<article class=\"clip\" data-search=\"").append(searchText).append("\">")
                        .append("<div class=\"clip-info\"><p class=\"clip-meta\">").append(date)
                        .append(" · #").append(id);
                if (!site.isEmpty()) cards.append(" · ").append(site);
                cards.append("</p><h3>").append(title).append("</h3><p class=\"clip-state\">")
                        .append(esc(state)).append("</p></div><div class=\"clip-actions\">")
                        .append(actions).append(favBtn).append("</div></article>");
            }
            String clips = cards.length() > 0
                    ? "<section id=\"clipList\" class=\"clips\" aria-label=\"投屏记录\">" + cards + "</section>"
                    : "<section id=\"clipList\" class=\"clips\" aria-label=\"投屏记录\"></section>";
            clips += "<section id=\"clipEmpty\" class=\"empty" + (cards.length() > 0 ? " hidden" : "")
                    + "\"><h3>还没有投屏记录</h3><p>从手机向电视果投屏后，片库会在下次轮询时更新。</p></section>";

            long total = totalBytes(), used = usedBytes(), free = freeBytes(), dl = downloadBytes();
            int pct = (total > 0 && used >= 0) ? (int) (used * 100 / total) : 0;
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
            String metrics = "<section class=\"library-metrics\" aria-label=\"片库概览\">"
                    + "<div><small>投屏历史</small><strong>" + store.size() + " <em>条</em></strong></div>"
                    + "<div><small>已收藏</small><strong>" + store.favoriteCount() + " <em>条</em></strong></div>"
                    + "<div title=\"整机已用 " + pct + "% · 已下载 " + fmtSize(dl) + "（" + fileCount() + " 个文件）\">"
                    + "<small>设备可用空间</small><strong>" + fmtSize(free) + "</strong>"
                    + "<div class=\"track\"><div class=\"fill\" style=\"width:" + pct + "%\"></div></div></div></section>";
            boolean resumeOn = store.isResumeOnBoot();
            // build 65 删 eyebrow/大标题，build 67 删副标题与「⭐ 查看收藏」，build 68 删「全部投屏」标题行；导出 JSON 移到工具行（导航里没有的入口）
            String tools = "<div class=\"library-tools\">"
                    + "<input id=\"clipSearch\" class=\"clip-search\" type=\"search\" placeholder=\"搜索标题、站点、日期或 #编号\" aria-label=\"搜索投屏记录\">"
                    + "<label class=\"resume\" title=\"关闭后一次显示全部搜索结果\"><input type=\"checkbox\" id=\"pageToggle\" checked> 分页显示（每页 50 条）</label>"
                    + "<a class=\"btn\" href=\"/api/export\" title=\"导出全部投屏记录为 JSON 原始数据\">⬇ 导出 JSON</a>"
                    + "</div>";
            String bar = "<div class=\"bar\" style=\"margin-bottom:12px\">投屏即自动下载 · 数据变化自动更新，页面不刷新 · 直链有时效，太旧需重新投屏<br>"
                    + "<label title=\"关闭后：重启电视果只启动服务，不自动播放上次视频\" style=\"cursor:pointer;user-select:none\">"
                    + "<input type=\"checkbox\" id=\"resumeOnBoot\" onchange=\"setResume(this)\"" + (resumeOn ? " checked" : "")
                    + "> 重启后自动播放上次视频</label></div>"
                    + "<div id=\"clipPager\" class=\"pager\"><span class=\"page-info\" id=\"pageInfo\"></span>"
                    + "<button type=\"button\" class=\"btn\" id=\"pagePrev\">← 上一页</button>"
                    + "<button type=\"button\" class=\"btn\" id=\"pageNext\">下一页 →</button></div>";
            return "<div id=\"dyn\">" + metrics + tools + bar + clips + "</div>";
        }

        /** v23: WebDAV 说明页——在电脑上打开下载目录，明确「只读模式」和两种打开方式的区别 */
        /** UI-4: WebDAV 说明页在 assets/ui/webdav.html；UNC 仍用我们的 \DavWWWRoot，不加 \dav 后缀。 */
        private String webdavPageHtml() {
            String ip = localIp();
            String unc = "\\\\" + ip + "@18090\\DavWWWRoot";
            String url = "http://" + ip + ":" + PORT + "/dav/";
            return render("ui/webdav.html", uiMap(
                    "IP", esc(ip),
                    "PORT", String.valueOf(PORT),
                    "UNC", esc(unc),
                    "DAV_URL", esc(url),
                    "DL_DIR", esc(dlDir.getAbsolutePath())));
        }

        // v24: 原 downloadsHtml() 已删除——「已下载」页整体合并进 manageHtml()：
        //      大文件名 / ⬇ 下载到电脑 / 完整目录路径 / 收藏切换 / SSE 自动刷新全部迁移过去。
        //      /downloads 路由改为 302 重定向到 /manage，旧书签和旧链接仍可用。

        /**
         * v18: 收藏列表页。数据来自 /api/favorites，支持按收藏时间 / 文件名排序。
         * UI-3 build 55: R4 后收藏永不自动清理（ensureSpace 只清未收藏旧文件）。
         */
        /** UI-4: 收藏页静态外壳与脚本在 assets/ui/favorites.html。 */
        private String favoritesHtml() {
            return render("ui/favorites.html", uiMap("FAV_COUNT", String.valueOf(store.favoriteCount())));
        }

        /**
         * v18: 设备状态页。CPU / 内存 + 存储空间 + 调试与 APK 安装。
         * 每 2 秒轮询 /api/list 与 /api/sysinfo；build 63 移除当前下载任务区域。
         */
        /** UI-4: 设备状态页静态外壳与脚本在 assets/ui/status.html。 */
        private String statusHtml() {
            return render("ui/status.html", null);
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
         * - build 64: 文件清单由分隔列表改为与主页一致的 .clips/.clip 卡片流
         * /downloads 路由改为 302 重定向到本页，旧书签不会 404。
         */
        /** UI-4: 管理页静态外壳与脚本在 assets/ui/manage.html。 */
        private String manageHtml() {
            return render("ui/manage.html", uiMap("DL_DIR", esc(dlDir.getAbsolutePath())));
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
                    String na = recFileName(a);
                    String nb = recFileName(b);
                    return na.compareToIgnoreCase(nb);
                }
                // 默认按收藏时间倒序（新的在前）
                return b.optString("fav_date", "").compareTo(a.optString("fav_date", ""));
            }
        });
        for (JSONObject r : favs) {
            JSONObject o = new JSONObject();
            // build 50 (R1): 带 uuid —— 手机收藏页的删除也走 /api/deletefull，缺 uuid 会被 409 拒绝
            String[] keys = {"id", "uuid", "title", "site_id", "record_date", "duration", "fav_date", "video_url"};
            for (String k : keys) {
                try { o.put(k, r.opt(k)); } catch (Exception ignored) {}
            }
            String fn = recFileName(r);
            File f = new File(dlDir, fn);
            try {
                o.put("file", fn);
                o.put("conflict", r.optBoolean("conflict", false)); // M1: 同名另存标记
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
                set.add(recFileName(r)); // M1: 收藏按实际文件名匹配
            }
        }
        return set;
    }

    /** 已下载文件清单：sort=name(默认)|size|date，供管理页排序 */
    private JSONArray filesJson(String sort) {
        JSONArray out = new JSONArray();
        File[] fs = dlDir.listFiles();
        List<File> list = new ArrayList<File>();
        // 复审 P2-3: 与 WebDAV 一致过滤 .part/.restart/.old，避免管理页把半成品当视频展示/删除
        if (fs != null) for (File f : fs) if (f.isFile() && !isTransientFile(f.getName())) list.add(f);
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
        if (fs != null) for (File f : fs) if (f.isFile() && !isTransientFile(f.getName())) sum += f.length();
        return sum;
    }

    /** 已下载文件个数 */
    private int fileCount() {
        File[] fs = dlDir.listFiles();
        int n = 0;
        if (fs != null) for (File f : fs) if (f.isFile() && !isTransientFile(f.getName())) n++;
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
        String raw = rawParam(query, key);
        return raw.isEmpty() ? "" : urlDecode(raw);
    }

    /** HHZ.3 D1: 取**未解码**的原始参数值，供「值内含分隔符、需逐项解码」的接口使用。 */
    private static String rawParam(String query, String key) {
        if (query == null) return "";
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals(key)) return kv[1];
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
        // CR-20: 旧实现用默认 Locale，部分 locale 下 "%.1f" 的小数点是逗号（"1,5MB"）。
        // 手机端 formatSize 已显式 Locale.US，这里统一。
        if (b < 0) return "未知";
        if (b < 1024) return b + "B";
        if (b < 1048576) return String.format(Locale.US, "%.1fKB", b / 1024.0);
        if (b < 1073741824) return String.format(Locale.US, "%.1fMB", b / 1048576.0);
        return String.format(Locale.US, "%.2fGB", b / 1073741824.0);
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
