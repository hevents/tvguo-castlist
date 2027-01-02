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
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
    /** build 119: 包内可见，DlnaLocator 拼 UPnP 事件回调地址要用（http://127.0.0.1:18090/upnp-cb） */
    static final int HTTP_PORT = PORT;
    /** UI-4 build 69: 网页构建徽标（layout.html 的 {{BUILD}}） */
    // v16 P3-2: 构建号抽成独立常量——BUILD_NO 严格纯数字（破缓存号用），BUILD_TAG 由它派生，
    // 同一事实不再两处表述，避免「build 100 hotfix」这类值让空格复发且无人察觉。
    private static final String BUILD_NO = "170"; // build 170 = v38 批次 E（P2-05 补全元数据不再 touch：Store.add(info, touchExisting) + Poller quietFill 只补字段不改时间/顺序 / P3-01 软导航跨脚本 epoch：panel.js newPageEpoch/__curPageEpoch + manage/favorites 改用 pageFetch、局部 epoch 快照守卫并忽略 AbortError）；build 169 = v38 批次 D（P1-07 partial 统一判定与兜底标记 .partial2 + 标记写失败内存拦截 / P2-03 索引加载失败≠空片库、/api/export 拒空导出 + /api/exportraw 只读原件、横幅三态与导出禁用 / Y03 批删 recordCommitted 汇总）；build 168 = v38 批次 C（P1-06 转存脚本持久化映射 收藏文件映射.txt，四处副本同步）；build 167 = v38 批次 B（P1-01 断点续传可信实体依据 EntityTrust/ResumePolicy + .rmeta 写 k + 206 强校验 + 已下满捷径收紧 / P1-02 Content-Range 总长 * 不写 getLen、crTotalUnknown 保持 partial + 至多一次确认探测）；build 166 = v38 批次 A（P0-01 HLS 空间决策改实际写入缺口步进守卫 / P2-04 渐进下载步进阈值 + 发布前收尾 / 观察 1 文案按删除数区分）；build 165 = v2.8 发版（v37 24/24 闭环；构建脚本统一 TMPDIR 化无 D:/ 硬编码 / versionCode 27 + versionName 2.8）；build 164 = v37 批次 D（P2-09 批删 500 上限按显示顺序 / P3-01 manage.html 请求序号守卫 / P3-02 进度轮询失败退避重试 / P3-03 搜索串补 #编号 / P3-04 批删 409 剩余批次数修正）；build 163 = v37 批次 C（P1-06 脚本截断保留冲突号 (n) + 本地唯一目标名分配 / P1-09 脚本全链 -LiteralPath + .part 转正 Move-Part 校验）；build 162 = v37 批次 B（P1-05 批删签名 v2 绑 uuid+可删集合 / P2-13 级联排 lan_only / P2-02 allocFileName 查磁盘 / P2-03 Store.save 16MB 上限 / P2-11 /api/delete 清 jobs + 已保存须有文件）；build 161 = v37 批次 A 热修（F-5 + F-6①~③ + F-7）；build 160 = v37 批次2（P1-02 Content-Range 总长解析互校 + P1-03 HLS 空片断言 + P1-01 断点实体旁路 meta 绑定 + P2-10 m3u8 跳转后按最终地址解析 + P2-05 Poller 按已存记录补全元数据）；build 159 = v37 批次1收尾（P2-04/F-1/F-2/P2-12/P3-05）；build 158 = P0-01/P0-02；build 157 = P1-07/P1-08；build 155~156 = v2.7 发版
    private static final String BUILD_TAG = "build " + BUILD_NO;
    /** v4 P2-2: Host 白名单的显式主机名。只查表、绝不做 DNS 解析——解析任意 Host 会重开 DNS Rebinding 口子。
     *  项目日常用 IP 访问，这些只是给习惯用主机名的人留的入口；要加新名字在这里改并重编。 */
    private static final java.util.Set<String> HOST_ALLOW_NAMES =
            java.util.Collections.unmodifiableSet(new java.util.HashSet<String>(
                    java.util.Arrays.asList("localhost", "tvguo.local", "tvguo-6.local")));
    /** UI-4: 模板缓存——assets/ui/ 下文件只读一次；Java8 非静态内部类不能放 static，故放外层类 */
    private static final Map<String, String> UI_CACHE = new ConcurrentHashMap<>();
    /** UI-4: 模板占位符 {{KEY}}，一次性替换，注入内容不再二次解析 */
    private static final Pattern UI_TOKEN = Pattern.compile("\\{\\{([A-Z_]+)\\}\\}");
    /** build 148 (OPT-12): ensureSpace 按 mtime 升序排序用的比较器（原先每次新建匿名实例）。 */
    private static final Comparator<File> OLDEST_FIRST = new Comparator<File>() {
        public int compare(File a, File b) {
            return Long.compare(a.lastModified(), b.lastModified());
        }
    };

    /** build 148 (OPT-11): looksLikeMedia 的容器头字符解码用常量——原先每次新下载最多 Charset.forName 3 次。 */
    private static final java.nio.charset.Charset ISO_8859_1 = java.nio.charset.Charset.forName("ISO-8859-1");
    /** build 147 (OPT-06/OPT-17): 常用正则预编译——原先每次调用都重新 Pattern.compile（每页渲染/每请求/每条搜索）。 */
    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("#[0-9a-fA-F]{6}");
    private static final Pattern DIGITS_PATTERN = Pattern.compile("[0-9]+");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern NON_PRINTABLE_ASCII_PATTERN = Pattern.compile("[^\\x20-\\x7E]");

    /** build 147 (OPT-06): themeVarsCss() / themeVarsJson() / /api/settheme 共用的 6 位 hex 颜色白名单校验。 */
    private static boolean isHexColor(String v) {
        return v != null && HEX_COLOR_PATTERN.matcher(v).matches();
    }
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
    // 复审 P2-5(v3): 声明为 ConcurrentHashMap 而非 Map——只有 CHM 重写了 compute() 为原子操作；
    // Map.compute() 默认实现是 get→apply→put 三步，不保证原子，会让防重入失效。
    private final ConcurrentHashMap<String, JSONObject> jobs = new ConcurrentHashMap<>();
    /** build 169（v38 P1-07）：标记文件落盘失败时的内存兜底集合（存成品名，不是标记名）。
     *  当前进程所有入口按 partial 拦截；后台重下成功或成品删除时由 clearPartial() 移除。 */
    private final Set<String> partialForced = Collections.synchronizedSet(new HashSet<String>());
    // 复审 P1-1(v3): 手机版 APK 上传校验基线。包名必须匹配，签名摘要须与 assets 内置正版包一致。
    private static final String MOBILE_PKG = "com.tvguo.castlist.mobile";
    private static volatile String cachedBuiltinMobileSign = null;
    // 复审 P1-1: 正在下载的临时文件集合。ensureSpace() 绝不能删别人的 .part/.restart/.old，
    // 否则并发下载互杀、甚至把截断文件发布成完成态。文件名在下载线程进入时登记、退出时移除。
    private final Set<String> activePartFiles = Collections.newSetFromMap(
            new ConcurrentHashMap<String, Boolean>());
    // v20 P2-2b: 正在被 /file/ 对外服务（播放/下载）的文件名。ensureSpace() 一律跳过，
    // 旧实现可能在电视/浏览器播放到一半时把本机文件删掉。
    // v26 P4-7: 改为「文件名 → 并发计数」。原 Set 在同名文件被两条连接同时服务时会出事：
    // 先结束的那条把名字整个移除，另一条还在传输的文件就此失去保护，
    // 碰上空间清理就会被删掉（列表里突然消失 / 续播 404）。
    private final ConcurrentHashMap<String, Integer> servingFiles =
            new ConcurrentHashMap<String, Integer>();
    // v26 P4-4: 列表 HTML 的渲染缓存（按数据指纹）。
    // SSE 每个客户端各自重渲染一次全量列表（561 条记录时每次约 1 秒级），
    // N 个客户端 = N 次渲染。缓存键与 SSE 判定「要不要重推」用的是同一个 dataFingerprint()，
    // 所以命中缓存不会改变页面的刷新时机与内容。
    private final Object listBodyLock = new Object();
    private String listBodyCache = null;
    private String listBodyCacheKey = null;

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

    /** v20 P2-2b: 只读「已取消」标记（下载线程在每个读循环里查） */
    private static boolean jobCanceled(JSONObject job) {
        if (job == null) return false;
        synchronized (job) {
            try { return job.optBoolean("canceled", false); } catch (Exception e) { return false; }
        }
    }

    /** v6 P3-2: 只读原因对外只回稳定简短文案，绝不外泄异常摘要（可能含路径/解析位置）。
     *  详细异常已在 Store.load() 里 Log.e，仅本机日志可见；本方法供 /api/list 与首页横幅共用。 */
    private static String publicStoreError(String detail) {
        if (detail == null || detail.isEmpty()) return "";
        return "索引文件损坏，已进入只读保护（原文件保留，请先导出备份）";
    }

    /** v1.31: TV 自身 Manifest 版本号。作为手机版版本号的最终回退值。 */
    private String appVersionName() {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /** v8 P3-7: 二维码卡片应显示「当前实际将被下载的手机版」版本号，而不是 TV 自身版本。
     *  /api/uploadmobile 只校验包名 / 签名 / versionCode，覆盖包完全可以是不同 versionName，
     *  此时读 TV 自身版本会显示错。优先读外置覆盖包（getFilesDir()/mobile.apk）的版本名，
     *  读不到（无覆盖包 → 走 assets 内置包，与 TV 双包统一版本）则回退 TV 自身 Manifest。
     *  用外层 ctx 直接构造路径，避开内部类 mobileOverride() 的可见性限制。 */
    private String mobileVersionName() {
        try {
            File ov = new File(ctx.getFilesDir(), "mobile.apk");
            if (ov.isFile() && ov.length() > 0) {
                android.content.pm.PackageInfo pi = ctx.getPackageManager()
                        .getPackageArchiveInfo(ov.getAbsolutePath(), 0);
                if (pi != null && pi.versionName != null && !pi.versionName.isEmpty())
                    return pi.versionName;
            }
        } catch (Exception ignored) {}
        return appVersionName();
    }
    // v4 P3-13: 去掉 final——stop() 会 shutdownNow，若同一实例再 start() 需重建线程池，
    // 否则会出现「端口在监听、所有连接被 RejectedExecutionException 拒绝」的假死。
    private ExecutorService pool = Executors.newCachedThreadPool();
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
    // v4 P3-14: 本次上传请求的 id（响应里带回），供调用方区分「我的请求 vs 别人的结果」。
    // 静态 Receiver 无法回传 id，故只做到「响应带 id + status 查询带 id」的轻量兼容层。
    private static volatile String lastInstallReqId = "";
    // v5 P3-1: 按 reqId 隔离安装状态，避免两个客户端先后上传时先上传者看到后者的结果。
    // Receiver 的广播不带 reqId，回调写到「当前活跃 reqId」这一条；无 reqId 查询仍取全局最新（兼容旧页面）。
    private static final ConcurrentHashMap<String, JSONObject> installStatusMap =
            new ConcurrentHashMap<String, JSONObject>();
    private static volatile String activeInstallReqId = "";
    // v5 P3-1: 手机版 APK 上传失败单独记录，不再复用安装状态（否则会把手机包失败显示成 APK 安装失败）
    private static volatile String lastMobileUploadStatus = "idle";

    /** v27: 供 InstallResultReceiver（Manifest 静态注册）回写安装结果 */
    public static void setInstallResult(String status, String name) {
        lastInstallStatus = status;
        if (name != null && !name.isEmpty()) lastInstallName = name;
        // v5 P3-1: 同步写入活跃 reqId 对应条目，让按 reqId 查询的客户端拿到自己的结果
        String rid = activeInstallReqId;
        if (rid != null && !rid.isEmpty()) {
            JSONObject one = new JSONObject();
            try {
                one.put("status", status);
                one.put("name", name == null ? "" : name);
                one.put("reqId", rid);
                one.put("ts", System.currentTimeMillis()); // v6 P3-5: 淘汰用时间戳
            } catch (Exception ignored) {}
            installStatusMap.put(rid, one);
        }
        trimInstallStatusMap(); // v6 P3-5: 广播回写后顺带淘汰
    }

    /** v6 P3-5: 安装状态表淘汰——已完成条目超过 1 小时清掉；仍超 32 条时按 ts 删最旧，
     *  但保留当前活跃 reqId。替代原「超限 clear() 全部」的粗暴做法（会丢其它客户端尚未轮询到的结果）。 */
    private static void trimInstallStatusMap() {
        try {
            long now = System.currentTimeMillis();
            long ttl = 60L * 60 * 1000; // 已完成条目保留 1 小时
            java.util.Iterator<java.util.Map.Entry<String, JSONObject>> it =
                    installStatusMap.entrySet().iterator();
            while (it.hasNext()) {
                java.util.Map.Entry<String, JSONObject> e = it.next();
                JSONObject v = e.getValue();
                String st = v == null ? "" : v.optString("status", "");
                long ts = v == null ? 0 : v.optLong("ts", 0);
                boolean terminal = st.startsWith("success") || st.startsWith("fail")
                        || st.startsWith("harden_") || "unknown".equals(st);
                // v7 P3-2: 非终态（installing/confirm）此前永不超时——客户端上传后进程被杀/
                // 广播丢失时条目永久占位。给非终态 30 分钟上限，超时标 unknown（保留 reqId
                // 供前端识别过期），之后按终态 1 小时 TTL 淘汰。活跃 reqId 仍受保护。
                boolean pending = "installing".equals(st) || "confirm".equals(st);
                long effTtl = pending ? 30L * 60 * 1000 : ttl;
                // v8 P3-1: 超时标记不再排除 activeInstallReqId。广播丢失 / 上传后卡在
                // installing 的条目往往正是活跃条目，此前被整条排除在超时外、永不标过期。
                // 「按容量淘汰」分支（下方 size>32）仍保留活跃条目保护，不被误删结果。
                if (ts > 0 && now - ts > effTtl) {
                    if (terminal) it.remove();
                    else if (v != null) {
                        // P3-10: 不再原地修改共享 JSONObject（读侧 /api/installstatus 另一线程 optString
                        // 非线程安全），构造新对象后整体替换 map 值，杜绝并发读写中间态
                        try {
                            JSONObject nv = new JSONObject();
                            nv.put("status", "unknown");
                            nv.put("expired", true);
                            nv.put("ts", now); // 重新计时，1 小时后按终态清掉
                            nv.put("reqId", v.optString("reqId", ""));
                            nv.put("name", v.optString("name", ""));
                            e.setValue(nv);
                        } catch (Exception ignored) {}
                    }
                }
            }
            while (installStatusMap.size() > 32) {
                String oldest = null;
                long minTs = Long.MAX_VALUE;
                for (java.util.Map.Entry<String, JSONObject> e : installStatusMap.entrySet()) {
                    if (e.getKey().equals(activeInstallReqId)) continue;
                    long ts = e.getValue() == null ? 0 : e.getValue().optLong("ts", 0);
                    if (ts < minTs) { minTs = ts; oldest = e.getKey(); }
                }
                if (oldest == null) break;
                installStatusMap.remove(oldest);
            }
        } catch (Exception e) {
            Log.w("CastList", "trimInstallStatusMap: " + e.getMessage());
        }
    }

    /** v5 P3-1: 手机包上传失败单独记录，不污染 APK 安装状态 */
    private static void setMobileUploadStatus(String status) {
        lastMobileUploadStatus = status;
    }

    public WebServer(Context ctx) {
        this.ctx = ctx;
        this.store = Store.getInstance(ctx);
        // 下载目录：app 外部私有目录，Android 11 无需存储权限即可读写
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        this.dlDir = new File(base, "downloads");
        if (!dlDir.exists()) dlDir.mkdirs();
        // v4 P2-3: 迁移 / .old 恢复移出构造函数——MainService.onCreate() 在主线程，
        // 全量序列化 + 目录扫描在低配机上可能卡几百毫秒。改到 start() 后的后台线程执行，
        // /api/list 可先返回（recFileName 有「无 file 字段回退标题」兜底）。
    }

    /**
     * v5 P2-7: 启动时清理残留的上传临时文件。
     * upload-*.apk 在 cache/apk_upload/，mobile-upload-*.apk 在 filesDir/，
     * 都是 createTempFile 唯一名；异常中断可能遗留，超过 24 小时才删，避免误删在途请求。
     */
    private void cleanupStaleUploads() {
        long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
        File[] dirs = { new File(ctx.getCacheDir(), "apk_upload"), ctx.getFilesDir() };
        String[] prefixes = { "upload-", "mobile-upload-" };
        for (int d = 0; d < dirs.length; d++) {
            File dir = dirs[d];
            if (dir == null || !dir.exists()) continue;
            File[] fs = dir.listFiles();
            if (fs == null) continue;
            for (File f : fs) {
                if (f.isFile() && f.getName().startsWith(prefixes[d])
                        && f.getName().toLowerCase(Locale.US).endsWith(".apk")
                        && f.lastModified() < cutoff) {
                    if (f.delete()) Log.i("CastList", "stale upload removed: " + f.getName());
                }
            }
        }
    }

    /**
     * v6 P2-8: 启动清理孤儿 .part.* / .restart —— 进程崩溃/断电/rename 失败会留下带记录 id 的
     * 临时文件；recoverOldFiles() 只管 .old、cleanupStaleUploads() 只管 upload-*，.part.* 一直无人回收。
     * 只删「超过 24h 且不在 activePartFiles（无活跃任务）」的孤儿；判定复用 isTransientFile()
     * 的精确规则（纯数字后缀），绝不前缀匹配误删「标题.part.extra.mp4」这类合法影片。
     */
    private void cleanupStaleParts() {
        try {
            long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
            File[] fs = dlDir.listFiles();
            if (fs == null) return;
            int removed = 0;
            for (File f : fs) {
                if (!f.isFile()) continue;
                String n = f.getName();
                if (n.endsWith(".old")) continue; // .old 由 recoverOldFiles() 处理，不在这里删
                if (PartialMark.isMarker(n)) continue; // build 157: 完整性标记不是残片，不能按 24h 回收（否则未验证文件会被"洗白"）
                // build 160（P1-01）：断点旁路 meta——残片仍在就跟着残片（不单删），孤儿 meta 才按 24h 回收
                if (ResumeMeta.isMarker(n) && new File(dlDir, ResumeMeta.fileNameOf(n)).isFile()) continue;
                if (!isTransientFile(n)) continue; // 精确匹配 .part.<数字> / .restart
                if (activePartFiles.contains(n)) continue; // 活跃下载任务，绝不动
                if (f.lastModified() >= cutoff) continue; // 24h 内的可能是刚失败待重试，保留
                if (f.delete()) {
                    removed++;
                    Log.i("CastList", "stale part removed: " + n);
                    // build 160（P1-01）：残片被回收，其旁路 meta 成对删除
                    File rm = new File(dlDir, n + ResumeMeta.SUFFIX);
                    if (rm.exists() && !rm.delete()) Log.w("CastList", "rmeta cleanup delete failed: " + rm.getName());
                }
            }
            if (removed > 0) Log.i("CastList", "cleanupStaleParts removed " + removed + " orphan part file(s)");
        } catch (Exception e) {
            Log.w("CastList", "cleanupStaleParts: " + e.getMessage());
        }
    }

    /**
     * v20 P3-4: 启动时回收「正式文件仍在、且已超 24 小时」的 .old 备份。
     * publishFile() 成功后本应删掉 .old；删除失败（被占用/权限）会永久隐形占盘——
     * diskStatsJson()/filesJson() 把它当 transient 隐藏，cleanupStaleParts() 又明确跳过，
     * 正常空间下永远不回收。正式文件不存在时**不动**，那是崩溃现场，交给 recoverOldFiles() 改回。
     */
    private void cleanupOldBackups() {
        try {
            long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
            File[] fs = dlDir.listFiles();
            if (fs == null) return;
            int removed = 0;
            for (File f : fs) {
                if (!f.isFile()) continue;
                String n = f.getName();
                if (!n.endsWith(".old")) continue;
                String orig = n.substring(0, n.length() - 4);
                if (!new File(dlDir, orig).isFile()) continue; // 正式文件不在 → 崩溃现场，等 recoverOldFiles
                if (f.lastModified() >= cutoff) continue;
                if (f.delete()) {
                    removed++;
                    Log.i("CastList", "stale .old removed: " + n);
                }
            }
            if (removed > 0) Log.i("CastList", "cleanupOldBackups removed " + removed + " stale .old file(s)");
        } catch (Exception e) {
            Log.w("CastList", "cleanupOldBackups: " + e.getMessage());
        }
    }

    /**
     * 复审 P1-2(v3): 把「启动标志 + 线程创建」放进 synchronized，确保 stop() 先到时
     * run() 不会无条件把 running 重新置 true。MainService 改调本方法而非直接 new Thread。
     */
    public synchronized void start() {
        if (running) return;
        // v4 P3-13: stop() 之后复用同一实例时重建线程池（当前 MainService 每次 new 实例，
        // 实际不触发；这里补齐契约，避免未来复用时假死）。
        if (pool.isShutdown()) pool = Executors.newCachedThreadPool();
        running = true;
        new Thread(this, "castlist-http").start();
        // v4 P2-3: 启动后的后台迁移——不阻塞主线程，Pool 的高索引线程与下载共用同一把 fileAllocLock。
        pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    migrateFileFields();
                    recoverOldFiles();
                    // v5 P2-7: 清理上次异常中断残留的上传临时文件（超过 24 小时才删，避免误删在途请求）
                    cleanupStaleUploads();
                    // v6 P2-8: 清理孤儿 .part.* / .restart（24h + 非活跃任务），回收长期占盘残片
                    cleanupStaleParts();
                    // v20 P3-4: 回收「正式文件仍在、超 24h」的 .old 备份（删除失败遗留的隐形占盘）
                    cleanupOldBackups();
                    // build 157（v37 P1-07）：成品已不在的孤儿完整性标记顺手清掉（成品仍在的标记保留）
                    cleanupOrphanPartialMarkers();
                    Log.i("CastList", "startup migration done (background)");
                } catch (Exception e) {
                    Log.w("CastList", "startup migration failed: " + e.getMessage());
                }
            }
        });
    }

    @Override
    public void run() {
        ServerSocket s = null;
        try {
            // 复审 P1-2(v3): 绑定与 running 检查放进同一把锁——start() 置 true 后才可能走到这里，
            // 若 stop() 抢先执行，这里直接 return，不再绑定端口。
            synchronized (this) {
                if (!running) return;
                s = new ServerSocket(PORT);
                server = s;
            }
            Log.i("CastList", "HTTP server listening on 0.0.0.0:" + PORT);
            Log.i("CastList", "download dir: " + dlDir.getAbsolutePath());
            while (running) {
                try {
                    Socket sock = s.accept();
                    try {
                        pool.execute(new Handler(sock));
                    } catch (java.util.concurrent.RejectedExecutionException ree) {
                        // 复审 P1-2(v3): stop() 已 shutdownNow 时 execute 会抛，关掉 socket 后退出。
                        try { sock.close(); } catch (Exception ignored) {}
                        if (!running) break;
                    }
                } catch (SocketException e) {
                    if (running) Log.w("CastList", "accept: " + e.getMessage());
                    break;
                }
            }
        } catch (Exception e) {
            Log.e("CastList", "HTTP server fatal: " + e.getMessage());
        } finally {
            // 复审 P1-2(v3): 无论正常退出还是异常，都必须关闭 ServerSocket 释放 18090，
            // 否则 START_STICKY 重建的新实例会 Address already in use。
            try { if (s != null) s.close(); } catch (Exception ignored) {}
            synchronized (this) { if (server == s) server = null; }
        }
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        pool.shutdownNow();
        // 复审 P1-2(v3): stop 置 false + close 后，run() 的 accept 会被 SocketException 唤醒退出，
        // finally 再兜底关闭一次；这里不 join（MainService.onDestroy 在主线程，join 会阻塞 ANR）。
    }

    /**
     * 让电视果系统播放器播放本机已下载的文件（v10）。
     * 原理：向本机 DLNA AVTransport 发 SetAVTransportURI，
     * URI 指向本 HTTP 服务的 /file/xxx（电视果自己拉自己的 18090 端口），再发 Play。
     * 实测 2026-11-24：TVGuoPlayer 的 ijkplayer 能正常打开该 URL 并播放。
     * build 118: 控制地址改由 {@link DlnaLocator} 发现（旧实现硬编码 39620，
     * 2026-12-25 实测设备已漂到 39630，导致本方法与 resumeLastPlayed 一并失效）。
     * @return null 表示成功，否则返回错误信息
     */
    public String playOnTv(String name) {
        if (name == null || name.isEmpty()) return "文件名不能为空";
        File f = new File(dlDir, new File(name).getName()); // getName 防路径穿越
        if (!f.isFile()) return "文件不存在: " + name;
        // build 157（v37 P1-07）：完整性未验证的文件禁止投到电视（重启后同样拦截）
        if (isPartialNow(f.getName())) return "文件完整性未验证，已禁用播放（请先在列表点「重试补全」）: " + name;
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
            // build 157（v37 P1-07）：完整性未验证的成品（含重启后靠磁盘标记恢复的）跳过，继续找更早的完整文件
            if (isPartialNow(fn)) {
                Log.i("CastList", "auto resume skip partial: " + fn);
                continue;
            }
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
        // build 118: 控制地址由 DlnaLocator 发现，不再硬编码 39620
        String ctrlUrl = DlnaLocator.get(ctx).controlUrl();
        if (ctrlUrl == null || ctrlUrl.isEmpty()) {
            throw new IOException("未发现本机 DLNA 服务（端口漂移或服务未就绪）");
        }
        String body = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                + "<u:" + action + " xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                + "<InstanceID>0</InstanceID>" + extraParams
                + "</u:" + action + "></s:Body></s:Envelope>";
        HttpURLConnection conn = null;
        try {
            URL url = new URL(ctrlUrl);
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
        } catch (IOException e) {
            // build 118: 失败后让 Locator 下次重新发现（端口可能又漂了）
            DlnaLocator.get(ctx).invalidate();
            throw e;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 复审 P2-3(v3): 指数退避 1.5s→3s→6s→…上限 15s，避免失败直链等待过久又不丢失大文件续传能力。 */
    private static long retryDelayMs(int retry) {
        long ms = 1500L << (retry - 1); // retry=1→1.5s, 2→3s, 3→6s, 4→12s, 5+→24s(封顶15s)
        return Math.min(ms, 15000L);
    }

    /**
     * 复审 P2-3(v3): 不可重试的下载错误（4xx 直链失效、非媒体内容等）。
     * 这类错误重试 30 次只会让用户白等 45 秒，遇到应立即失败。
     */
    private static class PermanentDownloadException extends IOException {
        PermanentDownloadException(String msg) { super(msg); }
    }

    /** 复审 P2-2(v3): 深拷贝记录快照，供下载线程在锁外安全读取；异常时退回原对象不阻断下载。 */
    private static JSONObject snapshotOf(JSONObject rec) {
        try { return new JSONObject(rec.toString()); }
        catch (Exception e) { return rec; }
    }

    /**
     * 后台下载指定 id（支持断点续传：已存在文件则续写）。
     * 公开方法：Web 手动下载 与 Poller 自动下载 共用同一套逻辑。
     * v12：HEAD 探测真实长度避免 HTTP 416；416 自动删残片重下；HLS(m3u8) 走分片合并。
     */
    public void startDownload(final String id, final JSONObject rec) {
        // 复审 P2-2(v3): Poller 的 store.add() 成功后把已进入 records 的活对象传进来，
        // 下载线程读取期间轮询线程可能 touch()/fillMissing() 并发 put()（org.json 内部是
        // 普通 LinkedHashMap，无同步保证）。入口先做深拷贝快照，后续只用快照。
        // /api/download 传来的 store.find() 已是副本，重复拷贝无害。
        final JSONObject snap = snapshotOf(rec);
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
        // 复审 P2-5(v3): putIfAbsent 后再 jobs.put 仍是 check-then-act——旧 job 为 done/error 时，
        // 两个并发请求可能都走到 jobs.put，各自提交下载任务（remoteLen<=0 时会完整重下并互相覆盖状态）。
        // 把「检查旧状态 + 决定替换」放进同一把锁里原子完成。
        // v5 P2-8: 原用 Map.compute()/BiFunction（API 24 起），但工程 minSdk=21，
        // Android 5.x/6.x 上会在运行期抛 NoSuchMethodError。改用 synchronized(jobs) 小锁，
        // 语义与 compute 完全一致，且 API 21 可用。
        final boolean[] shouldStart = new boolean[1];
        synchronized (jobs) {
            JSONObject prev = jobs.get(id);
            if (prev != null && "downloading".equals(jobStatus(prev))) {
                shouldStart[0] = false; // 有正在下载的任务，本次不启动，保留原 job
            } else {
                shouldStart[0] = true;  // 无任务或旧任务已结束 → 替换为新 job
                jobs.put(id, j);
            }
        }
        if (!shouldStart[0]) {
            // v22: 拒绝启动原本静默——「记录入库了但下载没跑」从此可查（#484 案例：无法复现原因）
            Log.w("CastList", "startDownload rejected for #" + id + ": already downloading");
            return;
        }

        // CR-07: pool.execute 在 try 之外，服务 stop()（pool.shutdownNow()）与重建竞态时
        // 会抛 RejectedExecutionException 且无人捕获 → job 永远停在 "downloading"，
        // 前端一直转圈，而上面的防重入检查又会一直拒绝重试，彻底卡死。
        // 这里失败时改写为 error 态，让前端能显示失败、用户可以重新点下载。
        try {
            pool.execute(new Runnable() {
            @Override
            public void run() {
                String fname = snap.optString("title", "video");
                try {
                    String url = snap.optString("video_url", "");
                    // v26 P4-6: 原先这里写 job.site="hls"（整 URL contains("m3u8") 判定），
                    // 但全仓没有任何读取方——前端「无限流」标签与 /api/jobs 进度都只看 j.live，
                    // jobSnapshot() 的消费方也不读 site。该字段只剩「误导未来维护者」的副作用：
                    // 整 URL 判定会重犯 v24「query 里含 m3u8 的普通 mp4 被标成 HLS」的误判，已删除。
                    // M1: 按「实际文件名」下载。同名不同片自动另存为「标题 (2).mp4」，永不覆盖旧片。
                    fname = allocFileName(id, snap);
                    // v20 P2-2a: 立即把最终文件名写进 job——ensureSpace() 需要它保护在途正式文件
                    // （旧实现下载中 job.file 一直是空串，同名正式文件可能被当成可回收旧片删掉）。
                    if (j != null) jobPut(j, "file", fname);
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
                        // build 125: HLS 判定只看 URL 路径部分（去掉 ?query）。原实现对整个 URL contains("m3u8")，
                        // 会把 query 里 base64 参数恰好含 "M3U8" 子串的普通 mp4 直链误判为 HLS（实测西瓜 rc= 参数命中，
                        // 把 241MB mp4 当 m3u8 文本读 → 撞 2MB 上限报「m3u8 过大」）。去 query 后路径含 m3u8 才走 HLS。
                        String urlPath = url;
                        int urlQuery = urlPath.indexOf('?');
                        if (urlQuery >= 0) urlPath = urlPath.substring(0, urlQuery);
                        if (urlPath.toLowerCase(Locale.US).contains("m3u8")) {
                            // build 155: downloadHls 把 playlist 里 #EXTINF 累加出的时长写进 hlsDur[0]（直播快照不写）
                            final String[] hlsDur = new String[1];
                            long size = downloadHls(url, out, id, j, hlsDur);
                            requireNonEmpty(out, size);
                            // v20 P2-2b: 记录已被删除 / 任务已取消 → 不发布孤儿文件
                            if (downloadOrphaned(id, j)) {
                                if (out.exists() && !out.delete()) Log.w("CastList", "canceled hls part delete failed: " + out.getName());
                                clearRmetaOf(out); // build 160（P1-01）：断点与旁路 meta 成对回收
                                jobs.remove(id);
                                Log.w("CastList", "record gone / canceled, skip HLS publish: #" + id);
                                return;
                            }
                            // v6 P2-6: 服务已停止（force-stop / 重建竞态）时不再发布，
                            // 避免旧实例线程把半截文件发布到正式名，与新实例并发写同一片。
                            // 写 error 而非停在 downloading——否则防重入检查会永久拒绝重试（CR-07 教训）。
                            if (!running) {
                                JSONObject aborted = new JSONObject();
                                try {
                                    aborted.put("status", "error");
                                    aborted.put("msg", "服务已停止，未完成发布，可重试");
                                    aborted.put("retrying", false);
                                } catch (Exception ignored) {}
                                jobs.put(id, aborted);
                                Log.w("CastList", "service stopping, skip HLS publish: " + fname);
                                return;
                            }
                            publishFile(out, finalOut);
                            // v21 P3-4: 发布后最终校验，关闭「检查通过 → 发布」与删除记录之间的 TOCTOU
                            if (discardIfOrphaned(id, j, finalOut)) return;
                            // build 157（v37 P1-07）：HLS 逐片下载成功即视为已通过校验——
                            // 清掉旧的「完整性未验证」旁路标记（重下成功后不再被拦截）。
                            clearPartial(fname);
                            // build 155: HLS 时长回填——downloadHls 从 media playlist 的 #EXTINF 累加得出
                            // （直播快照不回填，先不管）。与 mp4 流程同一闸门：只补缺失/为 0 的时长，
                            // 已有准确时长的不动；解析失败（null）保持原时长不变，绝不写坏数据。
                            try {
                                if (hlsDur[0] != null
                                        && Store.hmsSeconds(snap.optString("duration", "")) <= 0
                                        && store.fillDurationIfMissing(url, hlsDur[0])) {
                                    Log.i("CastList", "duration from HLS playlist #" + id + " -> " + hlsDur[0]);
                                }
                            } catch (Exception e) {
                                Log.w("CastList", "duration probe skip: " + e.getMessage());
                            }
                            JSONObject done = new JSONObject();
                            done.put("status", "done");
                            done.put("file", fname);
                            done.put("size", size);
                            done.put("msg", j != null && j.optBoolean("live", false) ? "完成(直播快照 · 已录首次列表)" : "完成(HLS)");
                            jobs.put(id, done);
                            Log.i("CastList", "HLS download done: " + fname + " " + size + "B");
                            return;
                        }

                        long total = downloadProgressive(url, out, j);
                        requireNonEmpty(out, total);
                        // v20 P2-2b: 记录已被删除 / 任务已取消 → 不发布孤儿文件
                        if (downloadOrphaned(id, j)) {
                            if (out.exists() && !out.delete()) Log.w("CastList", "canceled part delete failed: " + out.getName());
                            clearRmetaOf(out); // build 160（P1-01）：断点与旁路 meta 成对回收
                            jobs.remove(id);
                            Log.w("CastList", "record gone / canceled, skip publish: #" + id);
                            return;
                        }
                        // v6 P2-6: 服务已停止时绝不发布半截文件到正式名（发布后旧片会被挪成 .old），
                        // 磁盘正式片保持原样；写 error 态避免防重入检查永久拒绝重试（CR-07 教训）。
                        if (!running) {
                            JSONObject aborted = new JSONObject();
                            try {
                                aborted.put("status", "error");
                                aborted.put("msg", "服务已停止，未完成发布，可重试");
                                aborted.put("retrying", false);
                            } catch (Exception ignored) {}
                            jobs.put(id, aborted);
                            Log.w("CastList", "service stopping, skip publish: " + fname);
                            return;
                        }
                        publishFile(out, finalOut);
                        // v21 P3-4: 发布后最终校验，记录已删/任务取消则回收刚发布的正式文件
                        if (discardIfOrphaned(id, j, finalOut)) return;
                        // build 144: 时长兜底——电视没报过时长（空/00:00:00）时，直接从下载完成的
                        // mp4 容器（moov/mvhd）读出时长回填，不依赖电视端。只服务一般下载流程，
                        // HLS 链路不动；解析失败保持原时长，绝不写坏数据。
                        try {
                            String recDur = snap.optString("duration", "");
                            // build 145（v31 P4-3）：闸门与 Store/Poller 同一口径（兼容 00:00:00.000 等小数秒），
                            // <=0 即视为缺失/0，不再手写三个字面量。
                            if (Store.hmsSeconds(recDur) <= 0) {
                                String probed = DurationProbe.parseMp4(finalOut);
                                if (probed != null
                                        && store.fillDurationIfMissing(snap.optString("video_url", ""), probed)) {
                                    Log.i("CastList", "duration probed from file #" + id + " -> " + probed);
                                }
                            }
                        } catch (Exception e) {
                            Log.w("CastList", "duration probe skip: " + e.getMessage());
                        }

                        // v6 P2-7: 远端长度未知且无法确认完整性时，只把状态标为 partial，
                        // 绝不显示「完成」。文件仍已发布（requireNonEmpty 已保证非空），
                        // 前端据此给出「重试」入口，不改下载/发布判定链路。
                        JSONObject jsnap = jobSnapshot(j);
                        boolean lenUnknown = jsnap != null && jsnap.optBoolean("lenUnknown", false);
                        // build 157（v37 P1-07）：未通过校验 → 落盘旁路标记 <file>.partial（重启后仍按 partial 拦截）；
                        // 校验通过 → 清掉旧标记。此处是唯一会清标记的下载完成点，失败/取消分支都不清。
                        if (lenUnknown) markPartial(fname); else clearPartial(fname);
                        JSONObject done = new JSONObject();
                        done.put("status", lenUnknown ? "partial" : "done");
                        done.put("file", fname);
                        done.put("size", total);
                        done.put("total", total);
                        done.put("progress", 100);
                        done.put("speed", 0);
                        done.put("retrying", false);
                        done.put("msg", lenUnknown ? "已下载，但无法确认完整性（长度未知），建议重试" : "完成");
                        jobs.put(id, done);
                        Log.i("CastList", "download " + (lenUnknown ? "partial" : "done") + ": " + fname + " " + total + "B");
                    }
                } catch (final Exception e) {
                    // v20 P2-2b: 删除/清理已取消的任务不再回写 error（记录都没了），顺手回收自己的 .part
                    if (jobCanceled(j)) {
                        jobs.remove(id);
                        File part = new File(dlDir, new File(fname).getName() + ".part." + id);
                        if (part.exists() && !part.delete()) Log.w("CastList", "canceled part delete failed: " + part.getName());
                        File restart = new File(dlDir, new File(fname).getName() + ".part." + id + ".restart");
                        if (restart.exists() && !restart.delete()) Log.w("CastList", "canceled restart delete failed: " + restart.getName());
                        clearRmetaOf(part); // build 160（P1-01）：断点与旁路 meta 成对回收
                        clearRmetaOf(restart);
                        Log.i("CastList", "download canceled by delete: #" + id + " " + fname);
                        return;
                    }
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

    /** v20 P2-2b: 发布前校验——记录已被删除 / 任务已被取消 → 不再发布。
     *  旧实现在删除后仍会把下完的 .part 发布成正式文件，留下无记录的孤儿片。 */
    private boolean downloadOrphaned(String id, JSONObject job) {
        if (jobCanceled(job)) return true;
        try { return store.find(id) == null; } catch (Exception e) { return false; }
    }

    /** v21 P3-4: publishFile() 成功后复核记录/任务仍存在；否则删除刚发布的正式文件并移除任务，
     *  避免「删除记录 + 删文件」与「下载完成发布」交错时留下无记录的孤儿片。 */
    private boolean discardIfOrphaned(String id, JSONObject job, File finalOut) {
        if (!downloadOrphaned(id, job)) return false;
        if (finalOut.exists() && !finalOut.delete()) {
            Log.w("CastList", "orphan published file delete failed: " + finalOut.getName());
        }
        // build 159（119 核查 F-1）：仅当成品确实不在了才清完整性标记——删除失败时文件仍在盘上，
        // 清掉标记等于把「未验证」成品洗成可播放，违背 118「只有成品被删除才清」的承诺。
        if (!finalOut.exists()) clearPartial(finalOut.getName());
        jobs.remove(id);
        Log.w("CastList", "record gone / canceled after publish, orphan removed: #" + id
                + " " + finalOut.getName());
        return true;
    }

    /** v20 P2-2b: 删除/清理前先给在途任务打取消标记（线程在下个读循环退出，不再发布孤儿）。 */
    private void cancelJob(String id) {
        JSONObject job = jobs.get(id);
        if (job == null) return;
        if (!"downloading".equals(jobStatus(job))) return;
        jobPut(job, "canceled", true);
        Log.i("CastList", "download cancel requested: #" + id);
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

        // build 160（v37 P1-01）：重启后续传前先读断点旁路 meta 绑定实体。
        // build 167（v38 P1-01）：可信实体依据 = 强 ETag，或 Last-Modified + 已核实总长；
        //   无 .rmeta / v 不可信（含弱 ETag W/、空串、只有 len）的断点一律「归属不明」：
        //   不拼接、不采信，删残片与 meta 后从 0 整份重下（删除盲续传）。
        // build 161（v37 F-6②）：把 meta 里记录的总长留到块外，供后面 206 Content-Range 交叉核对。
        long metaLen = 0;
        if (exist > 0) {
            JSONObject rm = ResumeMeta.read(out);
            String mV = (rm != null) ? rm.optString("v", "") : "";
            long mLen = (rm != null) ? rm.optLong("len", -1) : -1;
            String mK = (rm != null) ? rm.optString("k", "") : "";
            boolean usable = ResumePolicy.entryUsable(rm != null, mV, mK, mLen, remoteLen);
            if (!usable) {
                Log.w("CastList", "resume evidence missing/untrusted — discard partial and redownload whole: "
                        + out.getName() + " " + exist + "B");
                if (out.exists() && !out.delete()) throw new IOException("无法删除旧断点");
                clearRmetaOf(out);
                exist = 0;
                if (job != null) {
                    jobPut(job, "validator", "");
                    jobPut(job, "validatorKind", "");
                    jobPut(job, "metaLen", 0);
                }
            } else if (mLen > 0 && remoteLen > 0 && mLen != remoteLen) {
                Log.w("CastList", "entity length changed (" + mLen + " -> " + remoteLen
                        + ") — discard partial: " + out.getName());
                if (out.exists() && !out.delete()) throw new IOException("无法删除旧断点");
                clearRmetaOf(out);
                exist = 0;
                if (job != null) {
                    jobPut(job, "validator", "");
                    jobPut(job, "validatorKind", "");
                    jobPut(job, "metaLen", 0);
                }
            } else {
                // build 161（v37 F-6②）：留作 206 Content-Range 总长交叉核对（HEAD 失败时唯一依据）
                if (mLen > 0) metaLen = mLen;
                // 绑定旧断点实体：续传带 If-Range，响应校验器必须回显一致（build 167 强校验）
                if (job != null) {
                    jobPut(job, "validator", mV);
                    jobPut(job, "validatorKind", ResumePolicy.boundKind(true, mV, mK));
                }
            }
        }
        if (job != null) jobPut(job, "metaLen", metaLen);

        // v17: 已下满直接返回，不再删掉重下（避免同标题重复任务白下一遍）
        // build 160（v37 P1-01）：捷径不再只信 HEAD（评审 R03：只经 HEAD 就发布、无 GET）——
        // 先拉一小段实体前缀与本地逐字节核对，总长以 Content-Range 为准；对不上整份重下。
        // build 167（v38 P1-01）：捷径仅在「可信依据 + 本次 206 回显同一校验器」时放行（V02）。
        if (remoteLen > 0 && exist == remoteLen) {
            if (verifyEntityPrefix(url, out, remoteLen, job)) {
                Log.i("CastList", "already complete (entity verified): " + out.getName() + " " + exist + "B");
                return exist;
            }
            Log.w("CastList", "entity mismatch on already-complete path — redownload: " + out.getName());
            if (out.exists() && !out.delete()) throw new IOException("无法删除旧成品断点");
            clearRmetaOf(out);
            exist = 0;
            metaLen = 0; // build 161（F-6②）：断点已作废，旧 meta 总长不再参与核对
            if (job != null) {
                jobPut(job, "validator", "");
                jobPut(job, "validatorKind", "");
                jobPut(job, "metaLen", 0);
            }
            // 落到正常流程整份重下
        }
        // v18 修复：HEAD 失败（remoteLen<=0，常见原因：直链过期返回 403）时**绝不删本地文件**。
        // 旧逻辑把"长度未知但有残片"也当垃圾删，导致用失效直链重试时把已下好的文件删掉。
        // 现在只有明确知道远端长度、且本地文件比远端大（数据错乱/URL 更换）时才删。
        boolean resume = remoteLen > 0 && exist > 0 && exist < remoteLen;
        if (exist > 0 && remoteLen > 0 && !resume) {
            Log.w("CastList", "discard oversized partial: " + out.getName()
                    + " local=" + exist + " remote=" + remoteLen);
            if (!out.delete()) Log.w("CastList", "delete stale failed");
            clearRmetaOf(out); // build 160（P1-01）：残片与其旁路 meta 成对回收
            exist = 0;
            metaLen = 0; // build 161（F-6②）：断点已作废
            if (job != null) {
                jobPut(job, "validator", "");
                jobPut(job, "validatorKind", "");
                jobPut(job, "metaLen", 0);
            }
        } else if (exist > 0 && remoteLen <= 0) {
            Log.w("CastList", "remote length unknown, KEEP local file and try resume: "
                    + out.getName() + " local=" + exist);
        }

        // build 160（v37 P1-01）：把当前已知实体标识 + 总长写进断点旁路 meta——
        // 中断/重启后的续传据此绑定（对不上整份重下，绝不拼接）。
        // build 167：仅仍持有可信断点时刷新（无依据残片已在上面丢弃）。
        if (exist > 0) writeResumeMeta(out, job); // build 160（P1-01）

        // v17: 长度探测失败时尽力下载一次，不做重试（无从判断是否下满）
        long total;
        if (remoteLen <= 0) {
            // v6 P2-7: 长度未知无法核对总长 → 在 job 上打标记，供 startDownload 完成时
            // 把状态标为 partial（不显示"完成"）。有历史 total 的短读仍走下方 throw 逻辑。
            if (job != null) jobPut(job, "lenUnknown", true);
            total = doHttpDownload(url, out, exist, job);
            if (job != null) metaLen = job.optLong("metaLen", metaLen);
            if (total < 0) {
                // 416：本地残片与服务端对不上，删掉整文件重下一次（仅此情况才删）
                Log.w("CastList", "416 with unknown length, retry whole file: " + out.getName());
                // build 159（119 核查 F-2 附注）：删残片前显式复核取消，与正常分支 416 路径对称
                if (jobCanceled(job)) throw new IOException("任务已取消（记录已删除）");
                if (out.exists() && !out.delete()) throw new IOException("无法删除残片");
                clearRmetaOf(out); // build 160（P1-01）：残片与旁路 meta 成对回收
                metaLen = 0;
                if (job != null) jobPut(job, "metaLen", 0);
                total = doHttpDownload(url, out, 0, job);
                if (total < 0) throw new IOException("HTTP 416（长度未知，整文件重试仍失败）");
                writeResumeMeta(out, job); // 重下成功一轮，刷新实体绑定
                if (job != null) metaLen = job.optLong("metaLen", metaLen);
            }
            // build 160（v37 P1-02）：HEAD 失败但 206 的 Content-Range 声明了实体总长——
            // 总长已核实，绝不把「一次区间响应」当全部：转入下方已知总长循环补齐。
            long crTotal = (job != null) ? job.optLong("crTotal", -1) : -1;
            boolean crTotalUnknown = job != null && job.optBoolean("crTotalUnknown", false);
            if (crTotalUnknown) {
                // build 167（v38 P1-02）：Content-Range 总长 `*` ——绝不用 getLen 清 lenUnknown；
                // 至多 1 次确认探测（Range: bytes=0-0 / HEAD）；仍为 * → 保持 partial 直接返回。
                long probed = -1;
                if (job != null && !job.optBoolean("crProbeDone", false)) {
                    jobPut(job, "crProbeDone", true);
                    probed = probeTotalConfirm(url, job);
                }
                if (probed > 0) {
                    Log.i("CastList", "length confirmed via probe (" + probed + "B), fill the rest: " + out.getName());
                    crTotal = probed;
                    crTotalUnknown = false;
                    if (job != null) {
                        jobPut(job, "crTotal", probed);
                        jobPut(job, "crTotalUnknown", false);
                    }
                } else {
                    Log.w("CastList", "Content-Range total unknown (*), keep partial: " + out.getName());
                    if (job != null) jobPut(job, "lenUnknown", true);
                    return total;
                }
            }
            if (crTotal > 0 && metaLen > 0 && crTotal != metaLen) {
                // build 161（v37 F-6②）：HEAD 失败但断点 .rmeta 有总长，206 声明的实体总长与它不符
                // → 断点属于另一个实体，绝不拿旧前缀拼新片：残片 + meta 一起丢弃，从 0 整份重下。
                Log.w("CastList", "entity changed (resume meta len=" + metaLen
                        + ", Content-Range total=" + crTotal + ") — discard partial, redownload whole: "
                        + out.getName());
                if (jobCanceled(job)) throw new IOException("任务已取消（记录已删除）");
                if (out.exists() && !out.delete()) throw new IOException("无法删除旧断点");
                clearRmetaOf(out);
                metaLen = 0;
                if (job != null) { jobPut(job, "crTotal", -1); jobPut(job, "metaLen", 0); }
                total = doHttpDownload(url, out, 0, job);
                if (total < 0) throw new IOException("HTTP 416（实体更换，整文件重试仍失败）");
                writeResumeMeta(out, job);
                long newLen = (job != null) ? job.optLong("getLen", -1) : -1;
                if (newLen > 0) {
                    remoteLen = newLen;
                    metaLen = newLen;
                    if (job != null) { jobPut(job, "lenUnknown", false); jobPut(job, "total", remoteLen); jobPut(job, "metaLen", metaLen); }
                } else {
                    // 分块响应拿不到总长：按已收为上限收口，lenUnknown 维持（诚实标注 partial）
                    remoteLen = total;
                    metaLen = 0;
                    if (job != null) jobPut(job, "metaLen", 0);
                }
            } else if (ContentRangePolicy.fillByCrTotal(crTotalUnknown, crTotal)) {
                Log.i("CastList", "length known via Content-Range (" + crTotal + "B), fill the rest: " + out.getName());
                remoteLen = crTotal;
                if (job != null) { jobPut(job, "lenUnknown", false); jobPut(job, "total", remoteLen); }
                // 落到下方 while (total < remoteLen) 循环继续补齐
            } else {
                // v20 P2-1: HEAD 失败但 GET 明确拿到 Content-Length 且已下满——长度其实已知，
                // 必须把 lenUnknown 清回 false，否则完整文件永久标 partial（手机端禁用播放/转存）。
                // build 167：仅 200 全量（非 206）才写 getLen，206 的 `*` 已在上方保持 partial 返回。
                if (job != null) {
                    long getLen = job.optLong("getLen", -1);
                    if (ContentRangePolicy.canClearLenUnknownByGetLen(crTotalUnknown, false, getLen, total, crTotal)) {
                        jobPut(job, "lenUnknown", false);
                        Log.i("CastList", "length known via GET (" + getLen + "B), clear lenUnknown: " + out.getName());
                    }
                }
                // v4 P2-7: HEAD 失败但 job 里保留着上一次探测到的 total 时，必须比对最终字节数，
                // 短读不能再当成功发布。没有 total 时维持原行为（仅 requireNonEmpty 兜底），
                // 不引入 UI 标注——那需要改前端契约，留作后续。
                if (job != null) {
                    long known = job.optLong("total", -1);
                    if (known > 0 && total < known) {
                        throw new IOException("下载不完整(" + total + "/" + known + ")，长度探测失败但已知期望长度");
                    }
                }
                return total;
            }
        } else {
            total = exist;
        }

        // v17: 自动重试循环。西瓜等 CDN 大文件常每传 100~200MB 断一次（timeout /
        //      Connection reset），旧版一次失败就永久 error 导致"下载不全"。
        //      现在失败后从磁盘实际大小续传，直到下满 remoteLen 为止。
        final int MAX_RETRY = 30;
        int retry = 0;
        while (total < remoteLen) {
            // build 158（v37 P0-02）：取消是终态——命中即退出，不再当普通断流重试
            // （旧实现把「任务已取消」当可重试异常：最多 30 轮，每轮重新建连、再次 ensureSpace 清理，C02）。
            if (jobCanceled(job)) throw new IOException("任务已取消（记录已删除）");
            try {
                total = doHttpDownload(url, out, total, job);
                writeResumeMeta(out, job); // build 160（P1-01）：每轮成功后刷新实体绑定（中断后可核对）
                if (job != null) metaLen = job.optLong("metaLen", metaLen);
            } catch (Exception e) {
                if (jobCanceled(job)) throw new IOException("任务已取消（记录已删除）");
                // 复审 P2-3(v3): 不可重试错误（4xx/非媒体）立即失败，不写 retrying、不等 45 秒。
                if (e instanceof PermanentDownloadException) {
                    if (job != null) jobPut(job, "retrying", false);
                    throw new IOException(e.getMessage());
                }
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
            try { Thread.sleep(retryDelayMs(retry)); } catch (InterruptedException ignored) { break; }
            if (job != null) { jobPut(job, "retrying", false); }
            continue;
        }
        if (job != null) { jobPut(job, "retrying", false); }
        if (jobCanceled(job)) throw new IOException("任务已取消（记录已删除）"); // build 158 P0-02：取消后不删残片、不重下
            // build 160（v37 P1-02）：HEAD 与 206 Content-Range 声明的实体总长不一致时，
            // 以 Content-Range 为准（它来自本次实际响应的实体）：短了继续补齐，长了就此收口。
            long crNow = (job != null) ? job.optLong("crTotal", -1) : -1;
            if (crNow > 0 && crNow != remoteLen) {
                if (metaLen > 0 && crNow != metaLen) {
                    // build 161（v37 F-6②）：断点 meta 记录的实体总长与本次 206 声明的总长不符
                    // → 实体已换代：残片整份作废（不拿旧前缀继续拼），下一轮从 0 重新下载。
                    Log.w("CastList", "entity changed (resume meta len=" + metaLen
                            + ", Content-Range=" + crNow + ") — discard partial and restart: " + out.getName());
                    if (jobCanceled(job)) throw new IOException("任务已取消（记录已删除）");
                    if (out.exists() && !out.delete()) throw new IOException("无法删除残片");
                    clearRmetaOf(out);
                    total = 0;
                    remoteLen = crNow;
                    metaLen = crNow;
                    if (job != null) { jobPut(job, "total", remoteLen); jobPut(job, "metaLen", metaLen); }
                    continue; // 立刻从 0 重下新实体（不消耗重试预算、不空等退避）
                } else {
                    Log.w("CastList", "entity total mismatch (HEAD=" + remoteLen
                            + ", Content-Range=" + crNow + ") — 以 Content-Range 为准: " + out.getName());
                    remoteLen = crNow;
                    if (job != null) jobPut(job, "total", remoteLen);
                }
            }
            if (total < 0) {
                    // 探测失准收到 416：删残片整文件重下一次
                    Log.w("CastList", "416 fallback: delete and redownload whole file");
                    if (out.exists() && !out.delete()) throw new IOException("无法删除残片");
                    clearRmetaOf(out); // build 160（P1-01）：残片与旁路 meta 成对回收
                    total = 0;
                    metaLen = 0;
                    if (job != null) jobPut(job, "metaLen", 0);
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
            try { Thread.sleep(retryDelayMs(retry)); } catch (InterruptedException ignored) { break; }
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
                // build 167（v38 P1-01）：只采纳可信校验器（强 ETag 优先，其次合法 Last-Modified；弱 ETag 忽略）
                if (job != null) {
                    String[] pk = EntityTrust.pick(c.getHeaderField("ETag"), c.getHeaderField("Last-Modified"));
                    if (!pk[0].isEmpty()) {
                        jobPut(job, "validator", pk[0]);
                        jobPut(job, "validatorKind", pk[1]);
                    }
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

    /**
     * build 167（v38 P1-02）：206 的 Content-Range 总长为 `*` 时至多一次确认探测。
     * 先发 `Range: bytes=0-0` 取数字总长；失败再 HEAD 取实体长度。仍无法确认返回 -1。
     */
    private long probeTotalConfirm(String url, JSONObject job) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            c.setRequestProperty("Range", "bytes=0-0");
            int code = c.getResponseCode();
            if (code == 206) {
                long[] parts = parseContentRange(c.getHeaderField("Content-Range"));
                if (parts != null && parts[2] > 0) return parts[2];
            } else if (code >= 200 && code < 300) {
                String cl = c.getHeaderField("Content-Length");
                if (cl != null) {
                    long n = Long.parseLong(cl);
                    if (n > 0) return n;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return probeContentLength(url, job);
    }

    /**
     * 执行一次 HTTP(S) 下载。exist>0 时带 Range 续写。
     * @return 最终文件总字节数；-1 表示收到 416（调用方删除残片重试）
     *
     * v18: j 非空时每 ~1 秒写入 size/speed/progress，
     * 供「设备状态」页展示：已下多少、网速、进度百分比。失败/中断不影响返回语义。
     * build 148 (OPT-13): 删除未使用的无 job 重载 probeContentLength(url) / doHttpDownload(url,out,exist)。
     */
    private long doHttpDownload(String url, File out, long exist, JSONObject j) throws IOException {
        // build 158（v37 P0-02）：取消是终态——已取消的任务不再发新请求（旧实现只在读循环查，入口不查）
        if (jobCanceled(j)) throw new IOException("任务已取消（记录已删除）");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (exist > 0) conn.setRequestProperty("Range", "bytes=" + exist + "-");
            // HHZ.3 M3: 续传必须绑定实体。带上首轮探测到的强校验标识，
            // 资源已变化时服务端应返回 200（整份）而不是 206（从旧偏移继续）。
            // build 167（v38 P1-01）：只有可信校验器（强 ETag / Last-Modified）才可作 If-Range。
            String savedValidator = (j == null) ? "" : j.optString("validator", "");
            String savedKind = (j == null) ? "" : j.optString("validatorKind", "");
            boolean savedTrusted = !EntityTrust.kindOf(savedValidator, savedKind).isEmpty();
            if (exist > 0 && savedTrusted) {
                conn.setRequestProperty("If-Range", savedValidator);
            }

            int code = conn.getResponseCode();
            if (code == 416) return -1; // 交给调用方删残片重下
            // 复审 P2-3(v3): 4xx 直链失效（403/404/410 等）属永久错误，重试无意义。
            // 408(超时)/429(限流) 例外，仍按可重试处理。
            if (code >= 400) {
                if (code >= 400 && code < 500 && code != 408 && code != 429) {
                    throw new PermanentDownloadException("HTTP " + code);
                }
                throw new IOException("HTTP " + code);
            }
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
            boolean sawRange206 = false; // build 167（v38 P1-02）：本次响应是否为 206（决定 getLen 只给 200 全量写）
            long crTotal = -1, crEnd = -1; // build 160（P1-02）：206 Content-Range 的实体总长 / 区间终点
            if (exist > 0) {
                if (code != 206) {
                    Log.w("CastList", "range ignored (HTTP " + code + "), restart from scratch: "
                            + out.getName());
                    restart = true;
                } else {
                    sawRange206 = true;
                    String cr = conn.getHeaderField("Content-Range");
                    long start = parseContentRangeStart(cr);
                    if (start != exist) {
                        throw new IOException("Content-Range 起点不符（期望 " + exist + "）: " + cr);
                    }
                    // build 160（v37 P1-02）：完整解析 Content-Range，实体总长交给上层互校与循环补齐
                    long[] crParts = parseContentRange(cr);
                    if (crParts != null) {
                        crEnd = crParts[1];
                        crTotal = crParts[2];
                    }
                    // build 167（v38 P1-02）：206 一律不写 getLen；数字总长写 crTotal，`*`/缺失显式标 crTotalUnknown
                    if (j != null) {
                        boolean crUnk = ContentRangePolicy.totalUnknown(true, crTotal);
                        if (!crUnk) {
                            jobPut(j, "crTotal", crTotal);
                            jobPut(j, "crTotalUnknown", false);
                        } else {
                            jobPut(j, "crTotal", -1);
                            jobPut(j, "crTotalUnknown", true);
                        }
                    }
                    // build 167（v38 P1-01）：带可信 If-Range 的 206 必须回显同一校验器（强 ETag 或 LM 一致），
                    // 缺校验器 / 不一致 / 数字总长与 .rmeta 不符 → 丢弃断点，从 0 整份重下（绝不拼接旧前缀）。
                    if (savedTrusted) {
                        String rEtag = conn.getHeaderField("ETag");
                        String rLm = conn.getHeaderField("Last-Modified");
                        boolean echoOk = EntityTrust.responseMatches(savedValidator, savedKind, rEtag, rLm);
                        long metaNow = (j == null) ? 0 : j.optLong("metaLen", 0);
                        if (!ResumePolicy.accept206(true, echoOk, crTotal, metaNow)) {
                            Log.w("CastList", "206 validator/total mismatch (saved=" + savedValidator
                                    + ", echoOk=" + echoOk + ", ETag=" + rEtag + ", Last-Modified=" + rLm
                                    + ", crTotal=" + crTotal + ", metaLen=" + metaNow
                                    + ") — discard partial, redownload whole: " + out.getName());
                            conn.disconnect();
                            conn = null;
                            if (out.exists() && !out.delete()) throw new IOException("无法删除旧断点");
                            clearRmetaOf(out);
                            if (j != null) {
                                jobPut(j, "validator", "");
                                jobPut(j, "validatorKind", "");
                                jobPut(j, "metaLen", 0);
                                jobPut(j, "crTotal", -1);
                                jobPut(j, "crTotalUnknown", false);
                                jobPut(j, "getLen", -1);
                            }
                            return doHttpDownload(url, out, 0, j);
                        }
                    } else if (j != null) {
                        // build 167（v38 P1-01）：本次 206 带可信强 ETag/LM 而此前无依据 → 采纳（弱 ETag 忽略），
                        // 同轮后续重试与旁路 .rmeta 都有可绑定的标识。
                        String[] pk = EntityTrust.pick(conn.getHeaderField("ETag"), conn.getHeaderField("Last-Modified"));
                        if (!pk[0].isEmpty()) {
                            jobPut(j, "validator", pk[0]);
                            jobPut(j, "validatorKind", pk[1]);
                            savedValidator = pk[0];
                            savedKind = pk[1];
                            savedTrusted = true;
                        }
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
                    // 复审 P2-3(v3): 非媒体内容（失效直链返回 HTML 错误页）属永久错误，立即失败。
                    throw new PermanentDownloadException("响应非媒体内容: " + ctype);
                }
            }

            long need = -1;
            try { need = Long.parseLong(conn.getHeaderField("Content-Length")); }
            catch (Exception ignored) {}
            // build 160（P1-02）：区间终点与 Content-Length 互校——不一致只记日志，
            // 实际判据是「实收字节 + Content-Range 总长」（上层循环补齐，不提前报 done）。
            if (crEnd >= 0 && need > 0 && crEnd != exist + need - 1) {
                Log.w("CastList", "Content-Range 区间与 Content-Length 不一致（end=" + crEnd
                        + " CL=" + need + "），按实际读取核对总长");
            }
            // build 167（v38 P1-01/P1-02）：非 206（200 全量，含首轮与 restart）按响应头重新绑定实体：
            //   采纳可信校验器（强 ETag / LM）；清旧实体的总长 / metaLen 残留；
            //   仅 200 全量且 Content-Length 存在时写 getLen（206 一律不写 getLen）。
            if (!sawRange206 && j != null) {
                String[] pk = EntityTrust.pick(conn.getHeaderField("ETag"), conn.getHeaderField("Last-Modified"));
                if (!pk[0].isEmpty()) {
                    jobPut(j, "validator", pk[0]);
                    jobPut(j, "validatorKind", pk[1]);
                } else {
                    jobPut(j, "validator", "");
                    jobPut(j, "validatorKind", "");
                }
                jobPut(j, "crTotal", -1);
                jobPut(j, "crTotalUnknown", false);
                jobPut(j, "metaLen", 0);
                if (ContentRangePolicy.shouldWriteGetLen(sawRange206, 0, need)) jobPut(j, "getLen", need);
                else jobPut(j, "getLen", -1);
            }

            // A03: restart 时从 0 开始写独立临时文件，旧成品一个字节都不动
            long base = restart ? 0 : exist;
            File target = restart ? new File(out.getPath() + ".restart") : out;
            // build 167（v38 P1-01）：解析到响应校验器与已核实总长的第一时间写目标临时文件的旁路 meta
            //   （206 数字总长 / 200 Content-Length 才写，总长 `*` 写 0；弱/无校验器写 v=""）。
            writeResumeMeta(target, j);
            // build 158（v37 P0-02）：等响应头期间可能已被取消（删记录 / 删批次）——进入清理前必须复核。
            // 旧实现：线程卡在 getResponseCode()，响应一到就继续 ensureSpace 删旧片，
            // 记录早已删掉也照删不误（C01）。取消在这里直接退出，一个文件都不碰。
            // build 159（F-2）：ensureSpace 带取消任务——清理进行中取消也能停下来。
            if (jobCanceled(j)) throw new IOException("任务已取消（记录已删除）");
            // build 166（v38 P2-04）：入口保持原有语义（已知总长按总长、未知只守预留线）；
            // 失败文案按实际删除数区分（观察 1），空间不足属不可重试错误。
            SpaceCheck entrySpace = ensureSpaceEx(need, target, -1, j);
            if (!entrySpace.ok) throw new PermanentDownloadException(spaceLowMessage(entrySpace, -1));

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
                // build 159（v37 P2-04）：读循环内周期复核预留线——无总长（need=-1）或长文件写到一半
                // 跌破预留线时，按与入口同一保护策略清理或中止；与 HLS 每 5 秒守护同款（X01 场景）。
                long lastSpaceCheck = System.currentTimeMillis();
                // build 160（P1-02）/ build 167（v38 P1-02）：进度分母优先用 206 声明的实体总长；
                //   200 全量（非 206）才用 Content-Length；206 未知总长 `*` 不得用区间长度冒充总长。
                long remote = ContentRangePolicy.progressDenominator(sawRange206, crTotal, need, base,
                        (j == null) ? 0 : j.optLong("total", 0));
                if (j != null) {
                    // build 167（v38 P1-02）：getLen 仅由上方「200 全量且 Content-Length 存在」写入，206 不写。
                    jobPut(j, "total", remote);
                }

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

                // build 166（v38 P2-04）：进入读循环前先建立「下一整步」余量（已知长度入口已按总长预检；
                // 未知长度/续传也保证可用 ≥ 预留线 + SPACE_STEP_BYTES），失败即抛错不发布。
                SpaceCheck step0 = ensureSpaceEx(SpaceBudget.SPACE_STEP_BYTES, target, -1, j);
                if (!step0.ok) throw new PermanentDownloadException(spaceLowMessage(step0, -1));
                long sinceCheck = 0;

                while ((n = is.read(buf)) > 0) {
                    // v20 P2-2b: 删除记录时打取消标记，下一个读循环就退出（不再给已删记录写完整片）
                    if (jobCanceled(j)) throw new IOException("任务已取消（记录已删除）");
                    fos.write(buf, 0, n);
                    total += n;
                    // build 166（v38 P2-04）：写入量步进守卫——两次检查之间最多写入 SPACE_STEP_BYTES，
                    // 任意一次写入后可用空间仍 ≥ 预留线（X01：快速写完不足 5 秒也不再击穿预留线）。
                    sinceCheck += n;
                    if (SpaceBudget.stepDue(sinceCheck)) {
                        sinceCheck = 0;
                        SpaceCheck step = ensureSpaceEx(SpaceBudget.SPACE_STEP_BYTES, target, -1, j);
                        if (!step.ok) throw new PermanentDownloadException(spaceLowMessage(step, -1));
                    }
                    // build 159（v37 P2-04）：每 5 秒复核一次预留线（ensureSpaceEx 带 j——清理中取消也能停）
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastSpaceCheck > 5000) {
                        lastSpaceCheck = nowMs;
                        SpaceCheck guard = ensureSpaceEx(0, target, -1, j);
                        if (!guard.ok) throw new PermanentDownloadException(spaceLowMessage(guard, -1));
                    }
                    if (j != null) {
                        long now = System.currentTimeMillis();
                        if (now - t0 >= 1000) {
                            long speed = (total - b0) * 1000 / Math.max(1, now - t0);
                            int pct = remote > 0 ? (int) (total * 100 / remote) : -1;
                            try {
                                jobPut(j, "size", total);
                                jobPut(j, "speed", speed);
                                jobPut(j, "msg", "下载中"); // v22: 清掉「准备中…」——直链下载此前全程 msg 陈旧
                                if (pct >= 0) jobPut(j, "progress", Math.min(100, pct));
                            } catch (Exception ignored) {}
                            t0 = now; b0 = total;
                        }
                    }
                }
                fos.flush();
                // build 166（v38 P2-04）：读循环结束、发布前的收尾检查——写入完成但可用空间低于预留线时不发布。
                SpaceCheck tailSpace = ensureSpaceEx(0, target, -1, j);
                if (!tailSpace.ok) {
                    throw new PermanentDownloadException("空间不足：写入完成但可用空间低于预留线，未发布；"
                            + spaceLowMessage(tailSpace, -1));
                }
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
                    // build 160（P1-01）：新实体整份落到断点位后，把新实体标识写进旁路 meta
                    //（旧 meta 属于被放弃的旧实体，留着会让重启后续传误判「实体已变化」）
                    writeResumeMeta(out, j);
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
    private String allocFileName(final String id, final JSONObject rec) throws IOException {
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
            // build 162（v37 P2-02）：首次分配同样查磁盘——无索引的孤儿同名文件（旧版本遗留 / 索引重建）
            // 不再被直接覆盖；已被占用的名字在「记录占用 ∪ 磁盘存在」下统一走同一套 (n) 序号。
            if (!taken.contains(base) && !new File(dlDir, base).exists()) {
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
            // 新-P3-4: file 字段落盘失败必须中止——否则用未持久化文件名下载，重启后成孤儿
            if (!store.setFile(id, cand, conflict)) {
                throw new IOException("file 字段落盘失败，本次下载中止（记录 file 字段未写入）");
            }
            if (conflict) {
                Log.w("CastList", "M1 同名冲突：记录 #" + id + " 另存为 " + cand + "（原名 " + base + " 已被占用）");
            }
        }
        return cand;
    }

    /**
     * 复审 P2-4(v3): 启动时恢复中断发布的 .old 备份。
     * publishFile() 先把旧成品改名 .old 再写新文件；若中途崩溃，旧片只剩 .old，
     * 而 isTransientFile() 会把 .old 从所有列表/统计里过滤 → 文件"消失"且空间无法回收。
     * 这里只做"正式文件不存在则把 .old 改回"的中断恢复，不主动删除任何 .old。
     */
    private void recoverOldFiles() {
        try {
            // v4 P2-3: 与下载线程共用 fileAllocLock——避免「恢复 .old → 正式文件名」
            // 与下载进程的 allocFileName/publishFile 竞争同一路径。
            synchronized (fileAllocLock) {
                File[] fs = dlDir.listFiles();
                if (fs == null) return;
                int recovered = 0;
                for (File f : fs) {
                    String n = f.getName();
                    if (!n.endsWith(".old") || !f.isFile()) continue;
                    String orig = n.substring(0, n.length() - 4); // 去掉 .old
                    File target = new File(dlDir, orig);
                    if (target.exists()) continue; // 正式文件在，说明 .old 是过期备份，保持不动
                    if (f.renameTo(target)) {
                        recovered++;
                        Log.i("CastList", "recovered .old -> " + orig);
                    } else {
                        Log.w("CastList", "recover .old failed: " + n);
                    }
                }
                if (recovered > 0) Log.i("CastList", "recovered " + recovered + " .old file(s) on startup");
            }
        } catch (Exception e) {
            Log.w("CastList", "recoverOldFiles: " + e.getMessage());
        }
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
            // build 162（v37 P2-13）：局域网投屏（lan_only）记录没有自己的文件，recFileName 只是
            // 按标题回退出的同名猜测——绝不能因「同名」把它卷进级联删除（否则会跟着删掉别人的视频）。
            if (r.optBoolean("lan_only", false)) continue;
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

    /** build 86: 管理页按文件名删除的签名——文件名 + 级联 id 集合。
     *  比 cascadeSig 多绑了文件名，防止“预览的是 A 文件、提交时 A 已被替换/改名”的错位。 */
    private static String fileDeleteSig(String fn, List<String> ids) {
        return JSONObject.quote(fn) + "|" + cascadeSig(ids);
    }

    /** build 86: 管理页批量删除的签名——排序后的文件名集合 + 合并后的级联 id 集合。 */
    private static String batchDeleteSig(List<String> names, List<String> ids) {
        List<String> sorted = new ArrayList<String>(names);
        Collections.sort(sorted);
        return new JSONArray(sorted).toString() + "|" + cascadeSig(ids);
    }

    /** build 162（v37 P1-05）：SHA-256 摘要前 16 位十六进制（签名用途，定长、稳定）。 */
    private static String sha16(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((s == null ? "" : s).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                int b = d[i] & 0xff;
                sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "0000000000000000";
        }
    }

    /**
     * build 162（v37 P1-05）：记录批删签名 v2 —— 同时绑定「所选集合」与「实际可删集合」：
     *   v2:&lt;foundHash&gt;:&lt;delIdsCsv&gt;
     *  - foundHash = 排序后每条「id:uuid」的摘要（身份绑定：记录消失 / uuid 变化 / id 被复用都算变化）；
     *  - delIdsCsv = 预览时实际可删（deletable）的 id 列表（升序逗号分隔，定长可控）。
     * 旧签名 cascadeSig(found) 只拼 id：预览后某记录的文件被删 → del 变大而签名不变 → 多删；
     * 删最大 id 后重启 id 被复用 → 旧签名命中新记录 → 误删（D07）。
     * 客户端（index.html / 手机 MainActivity）只把预览返回的 sig 原样回传，签名格式对其不透明。
     */
    private String recordBatchSig(List<String> found, List<String> del) {
        List<String> f = new ArrayList<String>(found);
        Collections.sort(f);
        StringBuilder fh = new StringBuilder();
        for (int i = 0; i < f.size(); i++) {
            String id = f.get(i);
            JSONObject r = store.find(id);
            if (i > 0) fh.append('\n');
            fh.append(id).append(':').append(r == null ? "" : r.optString("uuid", ""));
        }
        List<String> d = new ArrayList<String>(del);
        Collections.sort(d);
        StringBuilder dh = new StringBuilder();
        for (int i = 0; i < d.size(); i++) {
            if (i > 0) dh.append(',');
            dh.append(d.get(i));
        }
        return "v2:" + sha16(fh.toString()) + ":" + dh.toString();
    }

    /**
     * build 162（v37 P1-05）：校验 v2 批删签名（expectSig=预览返回，curSig=提交时按当前状态重算）。
     *  - 所选集合身份（id+uuid）必须与预览完全一致 → 否则 409（含 id 复用 / uuid 变化 / 记录消失）；
     *  - 当前可删集合必须是预览可删集合的子集：缩小（期间有记录的文件下好了）→ 自动跳过；
     *    变大或成员互换（预览时无文件的记录此刻可删）→ 409，绝不多删。
     * @return 0=通过（按当前 del 删除）；非 0=需 409
     */
    private static int checkRecordBatchSig(String expectSig, String curSig) {
        if (expectSig == null || curSig == null || !expectSig.startsWith("v2:") || !curSig.startsWith("v2:")) return 1;
        String rest = expectSig.substring(3);
        int sep = rest.indexOf(':');
        if (sep <= 0) return 1;
        String pFound = rest.substring(0, sep);
        String pDelCsv = rest.substring(sep + 1);
        String prefix = "v2:" + pFound + ":";
        if (!curSig.startsWith(prefix)) return 1; // 所选集合身份已变
        Set<String> pDel = new HashSet<String>();
        if (!pDelCsv.isEmpty()) {
            for (String x : pDelCsv.split(",")) if (!x.isEmpty()) pDel.add(x);
        }
        String curDelCsv = curSig.substring(prefix.length());
        if (!curDelCsv.isEmpty()) {
            for (String x : curDelCsv.split(",")) {
                if (!x.isEmpty() && !pDel.contains(x)) return 1; // 可删集合变大 / 换成员 → 拒绝
            }
        }
        return 0;
    }

    /** build 86: 解析 names=urlEncode(a)|urlEncode(b)…，逐项只解码一次（HHZ.3 D1），
     *  过滤空名/路径穿越/临时文件/重复项。 */
    private static List<String> parseDeleteNames(String raw) {
        List<String> names = new ArrayList<String>();
        if (raw == null || raw.isEmpty()) return names;
        Set<String> seen = new HashSet<String>();
        for (String enc : raw.split("\\|")) {
            if (enc.isEmpty()) continue;
            String n = new File(urlDecode(enc)).getName();
            if (n.isEmpty() || ".".equals(n) || "..".equals(n)) continue;
            if (isTransientFile(n)) continue;
            if (seen.add(n)) names.add(n);
        }
        return names;
    }

    /** build 86: 管理页单删的公共落盘逻辑——先删记录（一次 save），成功后才删文件。
     *  ids 为空表示纯文件（手工拷入 / WebDAV 写入，没有对应投屏记录），只删文件。 */
    private JSONObject performCascadeDelete(List<String> ids, String fn, JSONArray titles) {
        return performCascadeDelete(ids, fn, titles, false);
    }

    /** build 162（v37 P2-13）：skipFile=true 用于「只删记录、不碰文件」的场景——删除局域网投屏
     *  （lan_only）记录时，fn 只是按标题回退出的同名猜测，可能正好撞上别人的成品文件。 */
    private JSONObject performCascadeDelete(List<String> ids, String fn, JSONArray titles, boolean skipFile) {
        JSONObject out = new JSONObject();
        // v20 P2-2b: 先取消在途下载，线程退出后才删记录/文件（否则线程继续写已 unlink 的 inode）
        for (String rid : ids) cancelJob(rid);
        int deleted = ids.isEmpty() ? 0 : store.deleteIds(ids);
        boolean recordCommitted = ids.isEmpty() || deleted > 0;
        boolean fileDeleted = false;
        if (recordCommitted) {
            for (String rid : ids) jobs.remove(rid);
            if (skipFile) {
                // build 162（v37 P2-13）：文件、残片、完整性标记一概不碰
                fileDeleted = true;
            } else {
                File f = new File(dlDir, new File(fn).getName());
                fileDeleted = !f.exists() || (f.isFile() && f.delete());
                cleanupPartFiles(fn);
                if (fileDeleted) clearPartial(fn); // build 159（119 核查 F-1）：删除失败不清标记，未验证成品不能被洗白
            }
        }
        String msg = !recordCommitted ? "记录删除失败，文件已保留，请重试"
                : (!fileDeleted ? "记录已删除，文件残留，请到管理页删除" : "");
        try {
            out.put("ok", recordCommitted && fileDeleted);
            out.put("fileDeleted", fileDeleted);
            out.put("deletedCount", deleted);
            out.put("cascadeCount", ids.size());
            out.put("cascadeTitles", titles == null ? new JSONArray() : titles);
            out.put("recordDeleted", recordCommitted);
            out.put("msg", msg);
        } catch (Exception ignored) {}
        return out;
    }

    /** build 86: 管理页批删的公共落盘逻辑——记录一次 save 删除，成功后才删各文件。 */
    private JSONObject performBatchCascadeDelete(List<String> names, List<String> ids) {
        JSONObject out = new JSONObject();
        // v20 P2-2b: 先取消在途下载，线程退出后才删记录/文件
        for (String rid : ids) cancelJob(rid);
        int deleted = ids.isEmpty() ? 0 : store.deleteIds(ids);
        boolean recordCommitted = ids.isEmpty() || deleted > 0;
        int fileOk = 0, fileFail = 0;
        if (recordCommitted) {
            for (String rid : ids) jobs.remove(rid);
            for (String fn : names) {
                File f = new File(dlDir, new File(fn).getName());
                boolean ok = !f.exists() || (f.isFile() && f.delete());
                if (ok) fileOk++; else fileFail++;
                cleanupPartFiles(fn);
                if (ok) clearPartial(fn); // build 159（119 核查 F-1）：删除失败不清标记，未验证成品不能被洗白
            }
        } else {
            fileFail = names.size();
        }
        String msg = !recordCommitted ? "记录删除失败，文件已保留，请重试"
                : (fileFail > 0 ? "部分文件删除失败，请到管理页重试" : "");
        try {
            out.put("ok", recordCommitted && fileFail == 0);
            // build 169（v38 Y03）：显式给出记录是否提交成功，前端据此显示真实失败原因（只增不改）
            out.put("recordCommitted", recordCommitted);
            out.put("deletedFiles", fileOk);
            out.put("failedFiles", fileFail);
            out.put("deletedRecords", deleted);
            out.put("cascadeCount", ids.size());
            out.put("msg", msg);
        } catch (Exception ignored) {}
        return out;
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

    /** v20 P2-2a: 从下载临时名推出最终正式名（fname.part.<id>[.restart] → fname）；不合规则原样返回。 */
    private static String finalNameFromTemp(String n) {
        if (n == null || n.isEmpty()) return "";
        int i = n.lastIndexOf(".part.");
        if (i <= 0) return n;
        String rest = n.substring(i + 6);
        if (rest.endsWith(".restart")) rest = rest.substring(0, rest.length() - 8);
        if (rest.isEmpty() || rest.length() > 20) return n;
        for (int k = 0; k < rest.length(); k++) {
            if (rest.charAt(k) < '0' || rest.charAt(k) > '9') return n;
        }
        return n.substring(0, i);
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
                // v20 P2-2a: 活动下载的临时文件绝不删——删除记录时线程可能还在写它
                if (activePartFiles.contains(n)) continue;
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
                if (p.delete()) {
                    Log.i("CastList", "cleaned part file: " + n);
                    // build 161（v37 F-6③）：残片删掉后连带回收它的旁路 meta（旧实现漏删 .rmeta，
                    // 孤儿 meta 只能等启动 cleanupStaleParts 超过 24h 才回收）
                    File pm = ResumeMeta.metaFile(p);
                    if (pm.exists() && !pm.delete()) Log.w("CastList", "cleanup part meta failed: " + pm.getName());
                }
            }
            // build 161（v37 F-6③）：孤儿 .rmeta 回收——宿主残片已不存在（历史遗留 / 崩溃残留）时清掉
            for (File p : fs) {
                if (!p.isFile()) continue;
                String n = p.getName();
                if (!ResumeMeta.isMarker(n)) continue;
                String host = ResumeMeta.fileNameOf(n);
                if (!host.startsWith(prefix)) continue;
                String hs = host.substring(prefix.length());
                if (hs.endsWith(".restart")) {
                    hs = hs.substring(0, hs.length() - ".restart".length());
                }
                if (hs.isEmpty() || hs.length() > 20) continue;
                boolean digits = true;
                for (int i = 0; i < hs.length(); i++) {
                    char c = hs.charAt(i);
                    if (c < '0' || c > '9') { digits = false; break; }
                }
                if (!digits) continue;
                if (new File(dlDir, host).exists()) continue; // 宿主残片还在（含活动下载）→ meta 保留
                if (p.delete()) Log.i("CastList", "cleaned orphan part meta: " + n);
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
        if (PartialMark.isMarker(name)) return true; // build 157 (v37 P1-07): 完整性未验证旁路标记对列表/WebDAV/统计不可见
        if (ResumeMeta.isMarker(name)) return true; // build 160 (v37 P1-01): 断点实体旁路 meta 同样不可见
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
     * build 160（v37 P1-02）：完整解析 Content-Range（"bytes start-end/total"，total 可为 *）。
     *  旧 {@link #parseContentRangeStart} 只看起点：一次区间响应的 Content-Length 被
     *  当成「剩余全部」，base+need 被当成实体总长——服务器只给部分区间时提前报 done
     *  （评审 R04：只存 25% 仍报完成）。解析失败返回 null；start/end/total 任一缺失为 -1。
     */
    private static long[] parseContentRange(String cr) {
        if (cr == null) return null;
        try {
            String s = cr.trim();
            int sp = s.indexOf(' ');
            if (sp >= 0) s = s.substring(sp + 1).trim();
            int dash = s.indexOf('-');
            if (dash <= 0) return null;
            long start = Long.parseLong(s.substring(0, dash).trim());
            long end = -1, total = -1;
            int slash = s.indexOf('/');
            String endPart = (slash > dash) ? s.substring(dash + 1, slash).trim()
                    : s.substring(dash + 1).trim();
            if (!endPart.isEmpty() && !endPart.equals("*")) end = Long.parseLong(endPart);
            if (slash > dash) {
                String tot = s.substring(slash + 1).trim();
                if (!tot.isEmpty() && !tot.equals("*")) total = Long.parseLong(tot);
            }
            return new long[]{start, end, total};
        } catch (Exception e) {
            return null;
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
            String box = new String(h, 4, 4, ISO_8859_1);
            if ("ftyp".equals(box) || "moov".equals(box) || "mdat".equals(box)
                    || "free".equals(box) || "skip".equals(box) || "wide".equals(box)
                    || "styp".equals(box)) return true;                          // MP4 / MOV / 3GP / fMP4
        }
        if (len >= 12) {
            String riff = new String(h, 0, 4, ISO_8859_1);
            String avi = new String(h, 8, 4, ISO_8859_1);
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
        if (tmp.renameTo(target)) { clearRmetaOf(tmp); return; } // build 160（P1-01）：断点发布，旁路 meta 成对回收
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
        clearRmetaOf(tmp); // build 160（P1-01）：断点发布，旁路 meta 成对回收
        if (bak.exists() && !bak.delete()) {
            Log.w("CastList", "publishFile: 旧成品清理失败 " + bak.getName());
        }
    }

    /**
     * v12: HLS(m3u8) 下载。支持 master playlist（选第一个变体）+ media playlist；
     * 逐个下载 .ts 分片并按序拼接成 .mp4（MPEG-TS 容器可直接二进制拼接，ijkplayer/VLC 可播）。
     * 加密(EXT-X-KEY)流不支持，明确报错。
     * v13: 临时文件名带 id 防同标题并发写坏；卡死超时（连续 5 分钟无数据）防卡死。
     * v18: 过程实时上报 job.size（旧实现只在完成后写状态，HLS 任务永远显示「准备中 · 0B」）。
     * build 155: 新增出参 {@code durOut}——非直播快照时写入由 media playlist 的 #EXTINF 累加出的
     * 时长（"HH:MM:SS"，解析失败为 null）；直播快照（无 #EXT-X-ENDLIST）不写（先不管）。
     * @return 写入的总字节数
     */
    private long downloadHls(String masterUrl, File out, String taskId, JSONObject job, String[] durOut) throws IOException {
        // build 160（v37 P2-10）：正文与**最终响应地址**一起拿——跳转（30x）后相对路径必须
        // 按真实地址解析，否则分片仍指回旧目录（评审：主清单/变体/分片各按实际响应地址解析）。
        String[] got = httpGetText(masterUrl);
        String text = got[0];
        String baseUrl = got[1];
        if (text == null || text.trim().isEmpty()) throw new IOException("m3u8 为空");
        // v21 P3-1: httpGetText 现在把 HTTP 4xx/5xx、超时、超限等真实原因以 IOException 抛出，
        // 不再被内部 catch-all 吞成 null 后统一报「m3u8 为空」。
        // v20 P3-3: master 里的 #EXT-X-SESSION-KEY 不会出现在 variant 文本中，必须在原始文本上先拦；
        // 否则选到同密钥的变体后 text.contains("#EXT-X-KEY") 不成立，加密流被当明文拼接成坏片。
        if (text.contains("#EXT-X-SESSION-KEY")) {
            throw new IOException("加密 HLS(EXT-X-SESSION-KEY) 暂不支持");
        }

        // master playlist：含 EXT-X-STREAM-INF，取第一个变体 URL
        // build 161（v37 P2-10 残余 F-5）：直连 media playlist 且被 30x 跳转时，分片解析基址
        // 同样必须是最终响应地址（baseUrl）；旧代码回落原始 masterUrl → 跳转后分片仍指回旧目录。
        String mediaUrl = baseUrl;
        if (text.contains("#EXT-X-STREAM-INF")) {
            String first = null;
            for (String ln : text.split("\\r?\\n")) {
                String s = ln.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                first = s;
                break;
            }
            if (first == null) throw new IOException("master playlist 无变体");
            String[] vg = httpGetText(resolveUrl(baseUrl, first));
            mediaUrl = vg[1]; // build 160（P2-10）：变体同样以最终响应地址为分片解析基址（可能又跳了一跳）
            text = vg[0];
            if (text == null || text.trim().isEmpty()) throw new IOException("变体 playlist 为空");
        }
        if (text.contains("#EXT-X-KEY")) throw new IOException("加密 HLS(EXT-X-KEY) 暂不支持");
        // v18 P2-5: fMP4 / BYTERANGE 明确拒绝——init 段藏在 #EXT-X-MAP 里、BYTERANGE 会把整文件重复下载，
        // 当前实现必然漏 init 产出不可播放文件、或写出十几 GB 坏文件。完整支持另立需求。
        if (text.contains("#EXT-X-MAP") || text.contains("#EXT-X-BYTERANGE")) {
            throw new IOException("fMP4(EXT-X-MAP/EXT-X-BYTERANGE) 暂不支持");
        }

        // 收集分片 URL
        List<String> segs = new ArrayList<String>();
        for (String ln : text.split("\\r?\\n")) {
            String s = ln.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            segs.add(resolveUrl(mediaUrl, s));
        }
        if (segs.isEmpty()) throw new IOException("m3u8 无分片");
        Log.i("CastList", "HLS segments: " + segs.size());
        // v18 P2-4b: 真直播（无 ENDLIST）只录首次 playlist 快照——诚实标注，不再误导「还能录 X 分钟」
        boolean hasEndlist = text.contains("#EXT-X-ENDLIST");
        boolean liveSnapshot = !hasEndlist;
        // build 155: HLS 时长——media playlist 的 #EXTINF 逐段累加（纯文本，下载前就算好）。
        // 直播快照（无 ENDLIST）不回填：playlist 里只有当前窗口，先不管。
        if (durOut != null && !liveSnapshot) durOut[0] = DurationProbe.parseHlsPlaylist(text);
        // v20 P3-7: 直播属性写进 job.live——服务端首屏与 1 秒轮询都据此标「无限流」，
        // VOD 的 m3u8 不再被一律当成无限流。
        if (job != null) { try { jobPut(job, "live", liveSnapshot); } catch (Exception ignored) {} }

        // build 166（v38 P0-01）：首轮只守预留线（ensureSpaceEx(0)：低于预留线才清理，可回收不够就一个都不删直接拒）。
        // 旧实现第 20 片（短流一半）用实测均值外推剩余需求并 ensureSpace(need) 触发清理——
        // H02 前 20 片离群大分片会把实际 590 MiB 估成 2,596 MiB，空间足够也删光旧片。
        // 现在外推只写日志/job 提示（不参与任何删除或中止判定）；删除只按「实际写入缺口」步进（见下方读循环）。
        SpaceCheck firstSpace = ensureSpaceEx(0, out, hlsSpaceTrigger(), job);
        if (!firstSpace.ok) throw new IOException(spaceLowMessage(firstSpace, hlsSpaceTrigger()));
        // 复审 P2-9: out 本身已是 <fname>.part.<id>，旧实现再拼一层
        // <fname>.part.<id>.part.<taskId> —— 失败时留下双层后缀孤儿，
        // cleanupPartFiles()/isTransientFile() 都不认（后缀不再是纯数字）。
        // 直接复用 out，任务 id 已经在其名字里，仍满足并发隔离。
        File tmp = out;
        FileOutputStream fos = new FileOutputStream(tmp, false);
        long total = 0;
        // v18: 超时从「总时长 15 分钟」改为「卡死超时」——连续 5 分钟没有任何字节写入才放弃。
        // 原实现会必然杀掉超过 15 分钟的长直播录制（2 小时直播录到一半被强杀、残片变孤儿）。
        long lastProgress = System.currentTimeMillis();
        final long stallMs = 5L * 60 * 1000;
        long lastReport = 0;
        // v20: 录制中持续空间守护（用户提案：剩余小于阈值先删最旧未收藏记录，仍不够干净中止）。
        // 直播无限流没有总大小可估，只能边录边守——每 5 秒最多查一次 StatFs。
        long lastSpaceCheck = 0;
        // build 166（v38 P0-01）：实际写入量步进计数（跨分片累计，不按片清零——大量小分片也无法绕过）
        long sinceCheck = 0;
        final long trigger = hlsSpaceTrigger();
        // v19: 速度上报需要上一时刻的 size/tick——HLS 此前只报 size 不报 speed，界面永远没有 MB/s
        long lastSpeedSize = 0, lastSpeedTick = 0;
        // build 135（A 方案）：前 N 片实测采样——剩余空间按实测均值外推，
        // 不再用「第 0 片 × (片数-1) × 1.2」（旧公式假定各分片等大，实测误差 +78.5%）。
        long sampleSum = 0;
        int sampleCount = 0;
        boolean estimateChecked = false;
        byte[] buf = new byte[65536];
        try {
            for (int i = 0; i < segs.size(); i++) {
                if (jobCanceled(job)) throw new IOException("任务已取消（记录已删除）");
                if (System.currentTimeMillis() - lastProgress > stallMs)
                    throw new IOException("HLS 下载卡死（5 分钟无数据）");
                // v20: 每 5 秒查一次剩余空间——低于阈值先删最旧未收藏历史，仍不够则干净中止（不再写爆磁盘）
                if (System.currentTimeMillis() - lastSpaceCheck > 5000) {
                    lastSpaceCheck = System.currentTimeMillis();
                    SpaceCheck guard = ensureSpaceEx(0, out, trigger, job);
                    if (!guard.ok) {
                        throw new IOException(spaceLowMessage(guard, trigger)
                                + "——录制中止（可删除部分已下载视频后重新投屏续录）");
                    }
                }
                HttpURLConnection c = null;
                // build 135：本片起始字节位置——成功落盘后 total-segBegin 即本片实测大小（采样用）
                long segBegin = total;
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
                        long segLen = -1;
                        try { segLen = Long.parseLong(c.getHeaderField("Content-Length")); } catch (Exception ignored) {}
                        // build 166（v38 P0-01）：读前按「本片申报大小（上限 STEP）」做一次实际缺口预检，
                        // 不允许再把外推估算喂给 ensureSpace。空间不足属不可重试错误（直接中止，不重试本片）。
                        SpaceCheck segPre = ensureSpaceEx(SpaceBudget.nextStepNeed(segLen), out, trigger, job);
                        if (!segPre.ok) throw new PermanentDownloadException(spaceLowMessage(segPre, trigger));
                        InputStream is = c.getInputStream();
                        int n;
                        // v18 P3-2: 进度在读循环内每 500ms 更新——不再等整段读完才报（慢速大分片曾静默 14s）
                        while ((n = is.read(buf)) > 0) {
                            if (jobCanceled(job)) throw new IOException("任务已取消（记录已删除）");
                            fos.write(buf, 0, n); total += n; lastProgress = System.currentTimeMillis();
                            // build 166（v38 P0-01）：写入量步进守卫——两次检查之间最多写入 SPACE_STEP_BYTES，
                            // 保证任意一次写入后可用空间仍 ≥ 预留线（删除只发生在真实写过的缺口上）。
                            sinceCheck += n;
                            if (SpaceBudget.stepDue(sinceCheck)) {
                                sinceCheck = 0;
                                SpaceCheck step = ensureSpaceEx(SpaceBudget.SPACE_STEP_BYTES, out, trigger, job);
                                if (!step.ok) throw new PermanentDownloadException(spaceLowMessage(step, trigger));
                            }
                            if (job != null && System.currentTimeMillis() - lastReport > 500) {
                                long now = System.currentTimeMillis(); lastReport = now;
                                jobPut(job, "size", total);
                                if (lastSpeedTick > 0) { long dt = now - lastSpeedTick; if (dt > 0) jobPut(job, "speed", (total - lastSpeedSize) * 1000 / dt); }
                                lastSpeedSize = total; lastSpeedTick = now;
                                jobPut(job, "msg", liveSnapshot ? "下载中 · 直播快照" : "下载中");
                            }
                        }
                        is.close();
                        // build 160（v37 P1-03）：逐片核对实收字节数——0 字节 / 与 Content-Length
                        // 不符的空段不算成功：回退本片并重试；重试仍失败则整任务失败，不发布、
                        // 不回填总时长（旧实现 0 字节直接 break 且 lastErr=null，中间缺段的
                        // 文件照常报完成）。直播快照继续「不填时长」的旧口径，不受影响。
                        long segGot = total - before;
                        if (segGot <= 0 || (segLen > 0 && segGot != segLen)) {
                            lastErr = new IOException("分片 " + i + " 实收 " + segGot + "B"
                                    + (segLen > 0 ? "（声明 " + segLen + "B）" : "（空响应）"));
                            fos.flush();
                            fos.getChannel().truncate(before);
                            fos.getChannel().position(before);
                            total = before;
                            if (attempt < 2) {
                                Log.w("CastList", "HLS 分片 " + i + " 第 " + (attempt + 1) + " 次实收 " + segGot + "B，重试");
                                try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
                            }
                            continue; // finally 会 disconnect，进入下一次 attempt
                        }
                        lastErr = null;
                        // 分片读完补一次终值（保证 speed 最终归零前准确）
                        if (job != null) { jobPut(job, "size", total); jobPut(job, "msg", liveSnapshot ? "下载中 · 直播快照" : "下载中"); }
                        break;
                    } catch (IOException e) {
                        lastErr = e;
                        if (e instanceof PermanentDownloadException) throw e; // build 166：空间不足不重试本片
                        if (jobCanceled(job)) throw e; // build 158（v37 P0-02）：取消后不再重试本片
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
                // build 135（A 方案）：剩余空间按「前 N 片实测均值」外推，替代 v26-P3-1 的
                // 「第 0 片 × (片数-1) × 1.2」。旧公式假定各分片等大——实测《抓特务》第 0 片
                // 比平均分片大 49%，预检误差 +78.5%，ensureSpace 因此误删 14 个旧文件。
                // 新公式：均值对单片离群不敏感 + 余量 1.1，同片源误差 +11.1%（口径 ≤30%）。
                // 语义不变：空间根本不够就别开始录、别留半截残片（ensureSpace 失败即中止录制）。
                long segSize = total - segBegin;
                if (i < HlsSpace.ESTIMATE_SAMPLES && segSize > 0) {
                    sampleSum += segSize;
                    sampleCount++;
                }
                // build 142 (P4-4): 触发条件从「有效样本够数」改成「已处理片数够数」——
                // 前 20 片里只要有 1 片 0 字节，sampleCount 到 i=19 时最多 19，
                // 旧条件 sampleCount>=20 永远不成立，估算点整个丢失（之后也不再多采）。
                if (!estimateChecked && HlsSpace.estimateDue(i + 1, segs.size(), sampleCount)) {
                    estimateChecked = true;
                    int remaining = segs.size() - 1 - i;
                    long avg = HlsSpace.averageSize(sampleSum, sampleCount);
                    long need = HlsSpace.estimateRemaining(sampleSum, sampleCount, remaining);
                    long projected = HlsSpace.projectTotal(total, need);
                    Log.i("CastList", "HLS space estimate (log only): samples=" + sampleCount
                            + " avg=" + avg + "B remaining=" + remaining
                            + " need=" + need + "B written=" + total + "B projected=" + projected + "B");
                    // build 166（v38 P0-01）：外推只记日志 / 仅供展示的 job.spaceEst 提示，
                    // 不参与任何删除或中止判定（旧实现 ensureSpace(need) 会按外推值删旧片）。
                    if (job != null) { try { jobPut(job, "spaceEst", need); } catch (Exception ignored) {} }
                }
            }
            // build 166（v38 P0-01）：循环结束尾部复核（兜底）——最后不足一步的写入也必须满足预留线
            SpaceCheck tail = ensureSpaceEx(0, out, trigger, job);
            if (!tail.ok) throw new IOException(spaceLowMessage(tail, trigger));
        } finally {
            fos.close();
        }
        // A06: 旧实现「首次改名失败 → 删旧成品 → 二次改名不检查结果就 return total」，
        // 会造成旧片已删、新片没到位却仍报「完成」。改用 publishFile：
        // 失败时抛异常（任务标记 error），且旧成品要么完整保留、要么被完整替换。
        // 复审 P3-6(v3): HLS 合并时 tmp 与 out 同路径，Android/Linux 上 rename("a","a") 返回成功，
        // 但语义冗余；若换到不支持同路径 rename 的文件系统会误报「发布下载文件失败」。跳过即可。
        if (!tmp.equals(out)) publishFile(tmp, out);
        // v18 P2-4b: 把直播快照标记写进 job，caller 据此改完成文案
        if (job != null) { try { jobPut(job, "live", liveSnapshot); } catch (Exception ignored) {} }
        return total;
    }

    /** HTTP GET 文本（m3u8）。v21 P3-1: 失败抛 IOException 并保留真实原因（HTTP 状态码/超时/超限），
     *  不再吞成 null 让上层统一误报「m3u8 为空」。
     *  build 160（v37 P2-10）：返回 [正文, 最终响应地址]——跳转后相对路径必须按
     *  c.getURL() 的真实地址解析，按原始请求地址解析会把分片指回旧目录。 */
    private String[] httpGetText(String url) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            int code = c.getResponseCode();
            if (code >= 400) {
                // v18 P3-3: 404/5xx 报真实状态码——直链过期(403)/源站 404/真空可区分
                throw new IOException("m3u8 拉取失败: HTTP " + code);
            }
            InputStream is = c.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = is.read(b)) > 0) {
                baos.write(b, 0, n);
                // P3-13b: 2MB 上限，防错误源/恶意 m3u8 把内存打满；超限直接失败
                if (baos.size() > 2L * 1024 * 1024) {
                    try { is.close(); } catch (Exception ignored) {}
                    throw new IOException("m3u8 过大（超过 2MB 上限）");
                }
            }
            is.close();
            // build 160（P2-10）：正文 + 最终响应地址（跳转后相对路径按真实地址解析）
            return new String[]{ new String(baos.toByteArray(), "UTF-8"), c.getURL().toString() };
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("m3u8 拉取失败: " + e.getMessage());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 相对 URL 转绝对 URL（新-P3-13: 用 java.net.URL 规范化，正确处理 ../、./、query） */
    private static String resolveUrl(String base, String ref) throws MalformedURLException {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref;
        try {
            return new URL(new URL(base), ref).toString();
        } catch (Exception e) {
            // 回退旧拼接（极端写法兜底）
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

    /**
     * v18: 判断某个已下载文件是否被收藏。
     * M1: 按记录的实际文件名（file 字段）反查，不再按标题反推。
     */
    private boolean isFavoriteFile(File f) {
        // v21: 复用预计算集合，避免每次遍历全部记录（旧实现 224×407 导致 /api/files 慢 14 秒）
        return favoriteFileNames().contains(f.getName());
    }

    /** v20: HLS 录制空间触发阈值——用户提案「小于 500MB 就开始删历史」：
     *  大分区取 500MB（小分区仍按动态预留保系统安全）。 */
    private long hlsSpaceTrigger() {
        long dyn = Math.min(RESERVE_BYTES, Math.max(200L * 1024 * 1024, totalBytes() / 20));
        return Math.min(500L * 1024 * 1024, dyn);
    }

    /**
     * v26 P4-7: 登记一个正在对外服务的文件。同名文件可能被多个连接同时服务（电视在播、
     * 手机同时下载同一片），必须计数，不能用 Set 的「有 / 无」——先结束的连接会把名字
     * 整个移除，另一条还在传输的文件随即失去保护。
     * 实现约束：本工程用 android.jar 作 bootclasspath 编译，**不能用 lambda**
     * （无 LambdaMetafactory），也不能用 API 24+ 才有的 java.util.function（minSdk 21），
     * 因此这里用 synchronized 块 + Integer 计数；访问量极低，不构成瓶颈。
     */
    private void servingFilesAdd(String name) {
        synchronized (servingFiles) {
            Integer c = servingFiles.get(name);
            servingFiles.put(name, c == null ? 1 : c + 1);
        }
    }

    /** 取消登记：计数归零才真正移除，避免另一条在途连接失去保护 */
    private void servingFilesRemove(String name) {
        synchronized (servingFiles) {
            Integer c = servingFiles.get(name);
            if (c == null) return;
            if (c <= 1) servingFiles.remove(name);
            else servingFiles.put(name, c - 1);
        }
    }

    /** 该文件当前是否仍有连接在服务 */
    private boolean servingFilesBusy(String name) {
        synchronized (servingFiles) {
            Integer c = servingFiles.get(name);
            return c != null && c > 0;
        }
    }

    /**
     * 空间预检：若可用空间 - 本次需要 < 预留阈值，淘汰已下载文件直到空间足够。
     * build 49 (R4): 收藏文件一律不清理（兑现 UI「收藏可防止自动清理」承诺）；
     * 删除前一刻重新复核收藏状态，堵住「生成名单→删除」之间的竞态窗口。
     * exclude 是当前正在写的文件，跳过。
     */
    private synchronized boolean ensureSpace(long required, File exclude) {
        return ensureSpaceEx(required, exclude, -1, null).ok;
    }

    /** build 159（119 核查 F-2）：无取消感知的旧签名（内部调用沿用）。 */
    private synchronized boolean ensureSpace(long required, File exclude, long reserveOverride) {
        return ensureSpaceEx(required, exclude, reserveOverride, null).ok;
    }

    /** build 159（119 核查 F-2）四参旧签名：保留为 ensureSpaceEx().ok 薄包装（旧调用点/测试零改动）。 */
    private synchronized boolean ensureSpace(long required, File exclude, long reserveOverride, JSONObject cancelJob) {
        return ensureSpaceEx(required, exclude, reserveOverride, cancelJob).ok;
    }

    /** build 166（v38 P0-01）：带实际删除计数的空间检查结果（旧 ensureSpace 三签名保留为薄包装）。 */
    private static final class SpaceCheck {
        final boolean ok;
        final int deletedFiles;
        final int deletedRecords;
        SpaceCheck(boolean ok, int deletedFiles, int deletedRecords) {
            this.ok = ok;
            this.deletedFiles = deletedFiles;
            this.deletedRecords = deletedRecords;
        }
    }

    /** 当前预留线（与清理同一口径），供空间不足文案展示。 */
    private long reserveLine(long reserveOverride) {
        if (reserveOverride > 0) return reserveOverride;
        long total = totalBytes();
        return Math.min(RESERVE_BYTES, Math.max(200L * 1024 * 1024, total / 20));
    }

    /** 空间不足文案：按实际删除数区分（观察 1：未删任何旧文件时不得声称已清理）。 */
    private String spaceLowMessage(SpaceCheck sc, long reserveOverride) {
        return SpaceBudget.lowSpaceMessage(sc.deletedFiles, fmtSize(freeBytes()), fmtSize(reserveLine(reserveOverride)));
    }

    /**
     * build 159（119 核查 F-2）：带取消感知的空间清理。
     * cancelJob 非空时，删除循环每轮复核 jobCanceled——取消命中即停止再删
     * （已删掉的文件仍按既有语义连记录一次性落盘，避免「文件没了记录还在」），
     * 然后走结尾的不足判定返回 false，让上层中止下载。窗口：取消发生在
     * doHttpDownload 清理前复核之后、ensureSpace 逐文件删除进行之中（可能数秒）。
     * build 166（v38 P0-01）：返回实际删除的文件数与落盘记录数（SpaceCheck），旧签名委托 .ok。
     */
    private synchronized SpaceCheck ensureSpaceEx(long required, File exclude, long reserveOverride, JSONObject cancelJob) {
        int deletedFiles = 0, deletedRecords = 0;
        try {
            StatFs sf = new StatFs(dlDir.getPath());
            long avail = sf.getAvailableBytes();
            long total = sf.getTotalBytes();
            long reserve = reserveOverride > 0 ? reserveOverride
                    : Math.min(RESERVE_BYTES, Math.max(200L * 1024 * 1024, total / 20));
            if (required < 0) required = 0;
            if (avail - required >= reserve) return new SpaceCheck(true, 0, 0); // 空间充足，直接返回
            Log.w("CastList", "low space: avail=" + avail + " need=" + required
                    + " reserve=" + reserve + " -> cleanup (non-favorite first)");

            File[] fs = dlDir.listFiles();
            if (fs == null) return new SpaceCheck(false, 0, 0);
            List<File> plain = new ArrayList<File>();   // 未收藏：唯一可清理对象
            String excludePath = exclude == null ? "" : exclude.getAbsolutePath();
            Set<String> favAtList = favoriteFileNames(); // 名单生成时的收藏快照
            // P2-4A: 保护本次下载正式文件 finalOut + 所有活跃 job 的目标文件——
            // 避免"新片还没下成、旧片先被清掉"。活跃 job 的 file 即其 finalOut。
            Set<String> protectedFinal = new HashSet<String>();
            if (exclude != null) {
                protectedFinal.add(new File(excludePath).getName());
                // v20 P2-2a: exclude 是下载中的 .part 名，真正要保护的是它的最终正式名
                String fin = finalNameFromTemp(new File(excludePath).getName());
                if (!fin.isEmpty()) protectedFinal.add(fin);
            }
            for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
                JSONObject snap = jobSnapshot(e.getValue());
                if (snap == null) continue;
                String st = snap.optString("status", "");
                if ("downloading".equals(st) || "partial".equals(st)) {
                    String f = snap.optString("file", "");
                    if (!f.isEmpty()) protectedFinal.add(new File(f).getName());
                }
            }
            // build 148 (OPT-12): 两遍目录遍历合并为一遗，循环外取一次 now，
            // 过滤条件与旧实现完全一致（plain 仍排除 transient/收藏/在途/正在用；stale .part 仍 >30 分钟）。
            List<File> staleParts = new ArrayList<File>();
            long now = System.currentTimeMillis();
            for (File f : fs) {
                if (!f.isFile()) continue;
                if (PartialMark.isMarker(f.getName())) continue; // build 157: 完整性标记绝不清理（只能随成品删或由 done 清），否则未验证文件会被"洗白"
                if (!excludePath.isEmpty() && f.getAbsolutePath().equals(excludePath)) continue;
                if (protectedFinal.contains(f.getName())) continue; // P2-4A: 保护在途正式文件
                if (isTransientFile(f.getName())) {
                    // v18 P2-3: 回收非活跃的 stale .part 残片（>30 分钟没动过；活跃集合绝不触碰）。
                    if (activePartFiles.contains(f.getName())) continue;
                    // build 160（P1-01）：断点旁路 meta 与其残片同生共死——残片仍在就绝不单删 meta，
                    // 否则重启后续传无法核对实体；孤儿 meta（残片已不在）按残片口径回收。
                    if (ResumeMeta.isMarker(f.getName())
                            && new File(dlDir, ResumeMeta.fileNameOf(f.getName())).isFile()) continue;
                    if (now - f.lastModified() < 30L * 60 * 1000) continue;
                    staleParts.add(f);
                } else {
                    if (favAtList.contains(f.getName())) continue; // 收藏一律不进清理名单
                    // 复审 P1-1: 活动集合安全保险（即便命名规则将来变化也不会误删在途任务）。
                    if (activePartFiles.contains(f.getName())) continue;
                    if (servingFilesBusy(f.getName())) continue; // v20 P2-2b: 正在播放/下载的文件不删（v26 P4-7：按并发计数判断）
                    plain.add(f);
                }
            }
            plain.addAll(staleParts);
            Collections.sort(plain, OLDEST_FIRST);

            // 删除前一刻重新取一次收藏快照：堵住「生成名单 → 实际删除」之间用户刚点收藏的竞态窗口。
            // 取整份快照一次（O(记录数)）而非逐文件 isFavoriteFile()（避免 N×M 性能退化）。
            Set<String> favBeforeDelete = favoriteFileNames();
            // build 158（v37 P0-01）：删之前先算「可回收上限」。
            // 旧实现是「先删后判」——删到底仍不够才返回 false，旧片与历史记录已被不可逆删掉却什么也没换来。
            // 现在：avail + 可回收 仍凑不够 required + reserve → 一个文件都不删，直接拒绝。
            long reclaimable = 0;
            for (File f : plain) {
                if (!favBeforeDelete.contains(f.getName())) reclaimable += f.length();
            }
            if (!SpaceGuard.canReach(avail, reclaimable, required, reserve)) {
                Log.w("CastList", "space refused before any delete: avail=" + avail
                        + " reclaimable=" + reclaimable + " need=" + required + " reserve=" + reserve
                        + " shortfall=" + SpaceGuard.shortfall(avail, reclaimable, required, reserve));
                return new SpaceCheck(false, 0, 0);
            }
            // v26 P4-4: 先一次性建立「文件名 → 记录 id 列表」映射。
            // 原实现每删一个文件就 store.all() 全量深拷贝一次、再 deleteIds() 一次全量落盘：
            // 清 20 个文件 = 20 次全量序列化 + 20 次全量写盘（每次都 fsync + rename），
            // 低端 SoC 上明显卡顿，且与 HLS 过度清理叠加。
            // 现在：1 次快照 + 1 次批量 deleteIds（= 1 次落盘），删除语义不变。
            Map<String, List<String>> idsByFile = new HashMap<String, List<String>>();
            try {
                JSONArray arr = store.all();
                for (int k = 0; k < arr.length(); k++) {
                    JSONObject rr = arr.optJSONObject(k);
                    if (rr == null) continue;
                    String fn = recFileName(rr);
                    if (fn == null || fn.isEmpty()) continue;
                    List<String> lst = idsByFile.get(fn);
                    if (lst == null) { lst = new ArrayList<String>(); idsByFile.put(fn, lst); }
                    lst.add(String.valueOf(rr.optInt("id")));
                }
            } catch (Exception ignored) {}
            List<String> batchIds = new ArrayList<String>();
            for (File f : plain) {
                if (avail - required >= reserve) break;
                // build 159（119 核查 F-2）：取消发生在清理进行中——不再继续删多余的旧片。
                // break 而非 return：已删的仍走下方一次性 deleteIds 落盘，保持「文件+记录」同删语义。
                if (cancelJob != null && jobCanceled(cancelJob)) {
                    Log.w("CastList", "space cleanup canceled mid-way: stop deleting (task canceled)");
                    break;
                }
                if (favBeforeDelete.contains(f.getName())) {
                    Log.i("CastList", "space cleanup skip (favorited meanwhile): " + f.getName());
                    continue;
                }
                long sz = f.length();
                if (f.delete()) {
                    deletedFiles++;
                    avail += sz;
                    clearPartial(f.getName()); // build 157 (v37 P1-07): 成品被清理，完整性标记跟着删（不留孤儿）
                    // build 160（P1-01）：被清理的是断点残片时，旁路 meta 成对回收
                    File rm = new File(dlDir, f.getName() + ResumeMeta.SUFFIX);
                    if (rm.exists() && !rm.delete()) Log.w("CastList", "rmeta cleanup delete failed: " + rm.getName());
                    // v21: 删文件连记录一起删——历史条数随清理真实下降（用户口径：删了就是删了）。
                    // 提醒方式 = 历史计数即时下降 + 条目从列表消失（页面 SSE 指纹变化自动重绘）。
                    List<String> ids = idsByFile.get(f.getName());
                    if (ids != null) {
                        for (String rid : ids) {
                            // v20 P2-2a: 在途下载的记录不在这里删——否则线程会把片子发布成孤儿
                            JSONObject jb = jobs.get(rid);
                            if (jb != null && "downloading".equals(jobStatus(jb))) continue;
                            batchIds.add(rid);
                        }
                    }
                    Log.i("CastList", "space cleanup deleted [non-favorite]: " + f.getName() + " " + sz + "B (record removed)");
                }
            }
            // v26 P4-4: 一次性落盘（原来每个文件一次全量写盘）
            if (!batchIds.isEmpty()) {
                try {
                    int n = store.deleteIds(batchIds);
                    Log.i("CastList", "space cleanup: " + n + " records removed in ONE save");
                    // build 140 / v29 P4-2: 落盘失败时 deleteIds() 会整体回滚并返回 0
                    // （记录仍在、rev 不变）。此时若照样 jobs.remove(rid)，就会出现
                    // 「文件已删 / 记录还在 / 任务状态消失」三者不一致，且 rev 没变 → SSE 不会推送。
                    // 与 /api/deletefull（L1470）、批量按名删除（L1498）两处的 recordCommitted 门控同写法。
                    if (n > 0) {
                        deletedRecords = n;
                        for (String rid : batchIds) jobs.remove(rid);
                    }
                } catch (Exception ignored) {}
            }
            if (avail - required < reserve) {
                Log.w("CastList", "still low space: no more reclaimable files (favorites kept)");
                return new SpaceCheck(false, deletedFiles, deletedRecords); // P2-4B: 删到底仍不够 → 上层中止下载
            }
            return new SpaceCheck(true, deletedFiles, deletedRecords);
        } catch (Exception e) {
            Log.w("CastList", "ensureSpace: " + e.getMessage());
            return new SpaceCheck(false, deletedFiles, deletedRecords);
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
            ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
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
            return new String(buf.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public void run() {
            try {
                socket.setSoTimeout(10000);
                // build 147 (OPT-01): 包一层 BufferedInputStream —— readLineBytes 原先逐字节 in.read()
                // 每字节一次系统调用；包装后每 8KB 一次。POST body / drainRequest 仍从同一个 in 读，
                // 缓冲里的剩余字节不会丢（与 BufferedReader 预读吞 body 的顾虑无关）。
                InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);

                // 解析请求行：GET /path?a=b HTTP/1.1
                String line = readLineBytes(in);
                if (line == null || line.isEmpty()) { socket.close(); return; }
                String[] parts = WHITESPACE_PATTERN.split(line);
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
                    // 复审 P3-4(v3): 原按 Java 字符数统计，UTF-8 多字节头部会低估实际字节数。
                    // 单行仍受 readLineBytes 的 MAX_LINE_BYTES 字节上限保护，这里修正累计值。
                    headerBytes += line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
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
                } else if ("NOTIFY".equals(method)) {
                    // build 119: UPnP 事件回调（本机 DLNA 服务推 LastChange）
                    routeNotify(path, in);
                } else {
                    send("HTTP/1.1 405 Method Not Allowed\r\nAllow: GET, HEAD, OPTIONS, PROPFIND, POST, NOTIFY\r\nContent-Length: 0\r\n\r\n");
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
                // v19: 顺带返回磁盘可用/总量（StatFs 各一次系统调用，几乎零成本）——
                // 主页 1 秒进度轮询据此实时刷新「设备可用空间」，不再停在页面加载那一刻。
                try {
                    // build 147 (OPT-03): 一次 StatFs 同时取 total/free（原来 freeBytes()+totalBytes() 各构造一次）
                    long[] tf = statPair();
                    out.put("freeBytes", tf[1]);
                    out.put("totalBytes", tf[0]);
                } catch (Exception ignored) {}
                sendJson(out.toString());
            } else if (path.equals("/api/list")) {
                JSONObject js = new JSONObject();
                try {
                    // 显示层站点修正 + 瘦身：手机端不用 video_url/image_url（核对零引用），
                    // TV 主页也不走此 JSON；只保留手机端需要的字段，380KB → 约 150KB。
                    JSONArray recs = store.all();
                    JSONArray outRecs = new JSONArray();
                    // build 148 (OPT-03/OPT-08): 一次目录扫描兼顾「downloaded」与磁盘统计，
                    // 不再对每条记录 new File(...).isFile()（口径不变：含 0 字节与 transient 名普通文件）。
                    DlScan scan = scanDlDir();
                    for (int i = 0; i < recs.length(); i++) {
                        JSONObject r = recs.optJSONObject(i);
                        if (r == null) { outRecs.put(r); continue; }
                        try {
                            JSONObject o = new JSONObject();
                            o.put("id", r.optInt("id"));
                            o.put("uuid", r.optString("uuid", ""));
                            o.put("title", r.optString("title", ""));
                            o.put("site_id", displaySiteId(r)); // 显示层修正 bilibili
                            o.put("record_date", r.optString("record_date", ""));
                            o.put("duration", r.optString("duration", ""));
                            o.put("fav_date", r.optString("fav_date", ""));
                            o.put("file", recFileName(r));
                            o.put("downloaded", scan.fileSizes.containsKey(recFileName(r)));
                            o.put("conflict", r.optBoolean("conflict", false));
                            o.put("lan_only", r.optBoolean("lan_only", false));
                            o.put("favorite", r.optBoolean("favorite", false));
                            outRecs.put(o);
                        } catch (Exception e) { outRecs.put(r); }
                    }
                    js.put("records", outRecs);
                    JSONObject jjobs = new JSONObject();
                    for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
                        jjobs.put(e.getKey(), jobSnapshot(e.getValue())); // CR-06: 快照
                    }
                    js.put("jobs", jjobs);
                    js.put("dlDir", dlDir.getAbsolutePath());
                    // build 147 (OPT-03): 一次 StatFs 取 total/free，used = total-free；
                    // diskStatsJson 复用同一对值 —— 原先单次 /api/list 约 7 次 StatFs。
                    long[] tf = statPair();
                    js.put("freeBytes", tf[1]);
                    js.put("totalBytes", tf[0]);
                    js.put("usedBytes", (tf[0] > 0 && tf[1] >= 0) ? (tf[0] - tf[1]) : -1);
                    // v17 P3-2: 复用 diskStatsJson()——同一套目录统计只实现一遍，目录扫描从 2 次降为 1 次；
                    // 响应结构（字段名/口径）不变，手机端不受影响。
                    JSONObject ds = diskStatsJson(tf[0], tf[1], scan);
                    js.put("downloadBytes", ds.optLong("downloadBytes"));
                    js.put("fileCount", ds.optInt("fileCount"));
                    // v34: 移除 aliasHost（tvguo.com 别名不可访问，只保留真实地址）
                    js.put("realUrl", "http://" + localIp() + ":" + PORT);
                    js.put("resumeOnBoot", store.isResumeOnBoot()); // v16: 开机自动重播开关状态
                    // v5 P2-5: 只读保护可观测性——前端据此显示横幅，避免"0 条=数据丢了"的误判
                    js.put("storeWritable", store.isWritable());
                    js.put("storeLoadedCount", store.size());
                    js.put("storeError", publicStoreError(store.getLoadError()));
                    // build 169（v38 P2-03）：只增不改——区分「加载失败（不是空片库）」/「只读（保存被拒）」/「正常」
                    js.put("storeState", store.isLoadFailed() ? "load_failed"
                            : (!store.isWritable() ? "readonly" : "ok"));
                    js.put("storeFailKind", store.isSaveRejected() ? "save_rejected" : store.getFailKind());
                } catch (Exception ignored) {}
                sendJson(js.toString());

            } else if (path.equals("/api/download")) {
                String id = param(query, "id");
                JSONObject rec = store.find(id);
                if (rec == null) {
                    sendJson("{\"ok\":false,\"msg\":\"记录不存在\"}");
                    return;
                }
                // v20 P3-10: 可选 uuid 绑定（与 /api/deletefull 同口径）——旧页面缓存里 id 复用后
                // 可能误下新片；带 uuid 不匹配时 409。不带 uuid 的旧客户端仍兼容。
                String reqUuid = param(query, "uuid");
                if (!reqUuid.isEmpty()) {
                    String recUuid = rec.optString("uuid", "");
                    if (recUuid.isEmpty() || !recUuid.equals(reqUuid)) {
                        sendJson("{\"ok\":false,\"code\":409,\"needRefresh\":true,"
                                + "\"msg\":\"列表已更新，请刷新后重试\"}");
                        return;
                    }
                }
                JSONObject cur = jobs.get(id);
                if (cur != null && "downloading".equals(jobStatus(cur))) { // CR-06: 同步读
                    sendJson("{\"ok\":false,\"msg\":\"已在下载中\"}");
                    return;
                }
                startDownload(id, rec);
                sendJson("{\"ok\":true,\"msg\":\"已开始下载\"}");

            } else if (path.equals("/api/delete")) {
                // build 86: 管理页已改用 deletefull?name=&sig= 级联删除；本接口保留给旧页面/手工调用，
                // 只删文件、不动历史。临时文件一律拒绝（P3-3 无风险的一半）。
                String name = param(query, "name");
                String fn = new File(name).getName();
                if (isTransientFile(fn)) {
                    sendJson("{\"ok\":false,\"msg\":\"临时文件不能删除\"}");
                    return;
                }
                File f = new File(dlDir, fn); // getName 防路径穿越
                boolean ok = f.exists() && f.isFile() && f.delete();
                if (ok) clearPartial(fn); // build 157 (v37 P1-07): 成品删了，完整性标记跟着删
                int clearedJobs = 0;
                if (ok) {
                    // build 162（v37 P2-11）：成品删了，任务状态不能还停在「已保存」——
                    // 指向该文件的非在途任务一并移除（旧实现只删文件不动 jobs，/api/jobs 仍报 done）
                    JSONArray all = store.all();
                    for (int i = 0; i < all.length(); i++) {
                        JSONObject r = all.optJSONObject(i);
                        if (r == null) continue;
                        if (!fn.equals(recFileName(r))) continue;
                        String rid = String.valueOf(r.optInt("id"));
                        JSONObject jb = jobs.get(rid);
                        if (jb != null && !"downloading".equals(jobStatus(jb))) {
                            if (jobs.remove(rid) != null) clearedJobs++;
                        }
                    }
                }
                sendJson("{\"ok\":" + ok + ",\"clearedJobs\":" + clearedJobs + "}");

            } else if (path.equals("/api/deletepreview")) {
                // A02 安全网：删除前预览连带范围。支持两种入口：
                //  - id：列表/手机页按记录 id（原有）
                //  - name：管理页按文件名（build 86：管理页删除也级联删历史）
                String id = param(query, "id");
                String name = param(query, "name");
                String fn;
                List<String> ids;
                JSONArray titles = new JSONArray();
                boolean lanOnlyTarget = false;
                if (!id.isEmpty()) {
                    JSONObject rec = store.find(id);
                    if (rec == null) {
                        sendJson("{\"ok\":false,\"msg\":\"记录不存在\"}");
                        return;
                    }
                    fn = recFileName(rec);
                    if (rec.optBoolean("lan_only", false)) {
                        // build 162（v37 P2-13）：局域网记录只删它自己——级联范围不收集同名记录、
                        // 不碰同名文件（recFileName 只是按标题回退的猜测，可能撞上别人的成品）
                        lanOnlyTarget = true;
                        ids = new ArrayList<String>();
                        ids.add(id);
                        try { titles.put(rec.optString("title", "")); } catch (Exception ignored) {}
                    } else {
                        ids = collectCascadeIds(fn, titles);
                    }
                } else if (!name.isEmpty()) {
                    fn = new File(name).getName();
                    if (isTransientFile(fn)) {
                        sendJson("{\"ok\":false,\"msg\":\"临时文件不参与删除确认\"}");
                        return;
                    }
                    ids = collectCascadeIds(fn, titles);
                } else {
                    sendJson("{\"ok\":false,\"msg\":\"缺少 id 或 name\"}");
                    return;
                }
                File pf = new File(dlDir, new File(fn).getName());
                // 列表/手机按 id 走原 cascadeSig；管理页按文件名多绑一个文件名
                String sig = id.isEmpty() ? fileDeleteSig(fn, ids) : cascadeSig(ids);
                sendJson("{\"ok\":true,\"cascadeCount\":" + ids.size()
                        + ",\"cascadeTitles\":" + titles.toString()
                        + ",\"sig\":" + JSONObject.quote(sig)
                        + ",\"file\":" + JSONObject.quote(fn)
                        + ",\"fileExists\":" + (lanOnlyTarget ? false : pf.exists()) + "}");

            } else if (path.equals("/api/deletefull")) {
                // v31: 完整删除（级联）—— 支持两种入口：
                //  - id + uuid：列表/手机页（原有；uuid 防旧缓存 id 误删新片）
                //  - name + sig：管理页按文件名（build 86；sig 绑定文件名 + 级联集合）
                String id = param(query, "id");
                String name = param(query, "name");
                String fn;
                List<String> ids;
                JSONArray cascadeTitles = new JSONArray();
                if (!id.isEmpty()) {
                    JSONObject rec = store.find(id);
                    if (rec == null) {
                        sendJson("{\"ok\":false,\"msg\":\"记录不存在\"}");
                        return;
                    }
                    // build 50 (R1): 删除请求必须带目标记录的 uuid。
                    String reqUuid = param(query, "uuid");
                    String recUuid = rec.optString("uuid", "");
                    if (recUuid.isEmpty() || !recUuid.equals(reqUuid)) {
                        sendJson("{\"ok\":false,\"code\":409,\"needRefresh\":true,"
                                + "\"msg\":\"列表已更新，请刷新后重试（避免误删新视频）\"}");
                        return;
                    }
                    boolean lanOnlyRec = rec.optBoolean("lan_only", false);
                    fn = recFileName(rec);
                    if (lanOnlyRec) {
                        // build 162（v37 P2-13）：局域网记录只删记录本身，不碰任何文件（skipFile），
                        // 与 /api/deletepreview 的 id 分支同口径（ids=[id]，sig=cascadeSig([id])）
                        ids = new ArrayList<String>();
                        ids.add(id);
                        try { cascadeTitles.put(rec.optString("title", "")); } catch (Exception ignored) {}
                    } else {
                        ids = collectCascadeIds(fn, cascadeTitles);
                    }
                    // v10: sig 强制校验——TV 网页与手机 1.5 均带 sig；旧手机包（<1.5）会 409，需升级
                    String expectSig = param(query, "sig");
                    if (expectSig.isEmpty() || !expectSig.equals(cascadeSig(ids))) {
                        sendJson("{\"ok\":false,\"code\":409,\"needRefresh\":true,"
                                + "\"msg\":\"删除范围已变化，请重新确认后再删除\"}");
                        return;
                    }
                    sendJson(performCascadeDelete(ids, fn, cascadeTitles, lanOnlyRec).toString());
                } else if (!name.isEmpty()) {
                    fn = new File(name).getName();
                    if (isTransientFile(fn)) {
                        sendJson("{\"ok\":false,\"msg\":\"临时文件不能删除\"}");
                        return;
                    }
                    ids = collectCascadeIds(fn, cascadeTitles);
                    String expectSig = param(query, "sig");
                    if (expectSig.isEmpty() || !expectSig.equals(fileDeleteSig(fn, ids))) {
                        sendJson("{\"ok\":false,\"code\":409,\"needRefresh\":true,"
                                + "\"msg\":\"删除范围已变化，请刷新管理页后重试\"}");
                        return;
                    }
                    sendJson(performCascadeDelete(ids, fn, cascadeTitles).toString());
                } else {
                    sendJson("{\"ok\":false,\"msg\":\"缺少 id 或 name\"}");
                }

            } else if (path.equals("/api/setresume")) {
                // v16: 开机自动重播开关。on=1 开 / on=0 关；空参数返回当前状态
                String on = param(query, "on");
                if (!on.isEmpty()) store.setResumeOnBoot("1".equals(on) || "true".equalsIgnoreCase(on));
                sendJson("{\"ok\":true,\"resumeOnBoot\":" + store.isResumeOnBoot() + "}");

            } else if (path.equals("/api/favorite")) {
                // v18: 收藏/取消收藏。id=N&on=1|0；切换后 SSE 指纹变化会自动同步各标签页
                String id = param(query, "id");
                String on = param(query, "on");
                // v20 P3-10: 可选 uuid 绑定（与删除同口径）——旧缓存 id 复用后收藏可能打到新记录
                String reqUuid = param(query, "uuid");
                if (!reqUuid.isEmpty()) {
                    JSONObject rec = store.find(id);
                    String recUuid = rec == null ? "" : rec.optString("uuid", "");
                    if (rec == null || recUuid.isEmpty() || !recUuid.equals(reqUuid)) {
                        sendJson("{\"ok\":false,\"code\":409,\"needRefresh\":true,"
                                + "\"msg\":\"列表已更新，请刷新后重试\"}");
                        return;
                    }
                }
                boolean want = "1".equals(on) || "true".equalsIgnoreCase(on);
                boolean ok = store.setFavorite(id, want);
                boolean nowFav = store.isFavorite(id);
                // build 135: 收藏标记变更打点（id + on/off + 来源接口）——
                // 此前「收藏标记丢了」无从查证：唯一写入路径就是这两个接口，没有日志就无法回溯。
                Log.i("CastList", "fav change src=/api/favorite id=" + id + " on=" + (want ? 1 : 0)
                        + " ok=" + ok + " now=" + (nowFav ? 1 : 0));
                sendJson("{\"ok\":" + ok + ",\"favorite\":" + nowFav + "}");

            } else if (path.equals("/api/favfile")) {
                // v24: 管理页按「文件名」切换收藏。同标题多次投屏可能有多条记录指向同一 mp4，
                //      必须统一切换，否则"取消一条、另一条仍收藏"会让文件仍显示 ★。
                String name = param(query, "name");
                String on = param(query, "on");
                boolean want = "1".equals(on) || "true".equalsIgnoreCase(on);
                int n = 0;
                StringBuilder touched = new StringBuilder();
                JSONArray arr = store.all();
                // build 147 (OPT-04): 先按文件名收集命中 id，再交给 Store 批量切换——
                // 原先每条命中都 setFavorite() → 一次全量 save()，同名多条记录会连续落盘 2~5 次。
                List<String> hitIds = new ArrayList<String>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null) continue;
                    if (recFileName(r).equals(name)) hitIds.add(String.valueOf(r.optInt("id")));
                }
                List<String> doneIds = store.setFavoriteBatch(hitIds, want);
                for (int i = 0; i < doneIds.size(); i++) {
                    n++;
                    if (touched.length() > 0) touched.append(',');
                    touched.append(doneIds.get(i));
                }
                // build 135: 同上——按文件名切换收藏时把命中的记录 id 一并打点（查「标记丢了」的线索）
                Log.i("CastList", "fav change src=/api/favfile name=" + name + " on=" + (want ? 1 : 0)
                        + " count=" + n + " ids=" + touched);
                // n=0 表示该文件没有对应投屏记录（手工拷入等），无法标记收藏，前端会提示
                sendJson("{\"ok\":" + (n > 0) + ",\"count\":" + n + ",\"favorite\":" + want + "}");

            } else if (path.equals("/api/favorites")) {
                // v18: 收藏记录列表（JSON），供收藏页排序展示
                sendJson(favoritesJson(param(query, "sort")).toString());

            } else if (path.equals("/api/favpack")) {
                // build 121: 收藏批量下载脚本包（zip = bat 启动器 + tvguo-favpull.ps1，内嵌当前访问地址）
                sendFavPack();

            } else if (path.equals("/api/files")) {
                // v18: 已下载文件清单（含收藏标记），供管理页按名称/大小/日期排序
                sendJson(filesJson(param(query, "sort")).toString());

            } else if (path.equals("/api/deletebatchpreview")) {
                // build 86: 管理页批量删除预览——返回“文件数 + 会一起删掉的历史条数 + 签名”。
                String raw = rawParam(query, "names");
                List<String> names = parseDeleteNames(raw);
                if (names.isEmpty()) {
                    sendJson("{\"ok\":false,\"msg\":\"没有可删除的文件\"}");
                    return;
                }
                List<String> ids = new ArrayList<String>();
                Set<String> seenIds = new HashSet<String>();
                JSONArray titles = new JSONArray();
                for (String fn : names) {
                    JSONArray t = new JSONArray();
                    List<String> one = collectCascadeIds(fn, t);
                    try { for (int i = 0; i < t.length(); i++) titles.put(t.optString(i, "")); }
                    catch (Exception ignored) {}
                    for (String rid : one) if (seenIds.add(rid)) ids.add(rid);
                }
                sendJson("{\"ok\":true,\"files\":" + names.size()
                        + ",\"records\":" + ids.size()
                        + ",\"cascadeTitles\":" + titles.toString()
                        + ",\"sig\":" + JSONObject.quote(batchDeleteSig(names, ids)) + "}");

            } else if (path.equals("/api/deletebatchfull")) {
                // build 86: 管理页批量级联删除——先校验签名，再一次性删记录，最后删各文件。
                String raw = rawParam(query, "names");
                List<String> names = parseDeleteNames(raw);
                if (names.isEmpty()) {
                    sendJson("{\"ok\":false,\"msg\":\"没有可删除的文件\"}");
                    return;
                }
                List<String> ids = new ArrayList<String>();
                Set<String> seenIds = new HashSet<String>();
                for (String fn : names) {
                    for (String rid : collectCascadeIds(fn, null)) if (seenIds.add(rid)) ids.add(rid);
                }
                String expectSig = param(query, "sig");
                if (expectSig.isEmpty() || !expectSig.equals(batchDeleteSig(names, ids))) {
                    sendJson("{\"ok\":false,\"code\":409,\"needRefresh\":true,"
                            + "\"msg\":\"删除范围已变化，请刷新管理页后重试\"}");
                    return;
                }
                sendJson(performBatchCascadeDelete(names, ids).toString());

            } else if (path.equals("/api/recordbatchpreview")
                    || path.equals("/api/recordbatch")) {
                // build 137: 按**记录 id** 批量删除「没有对应文件」的投屏历史条目。
                // 为什么另起一套：现有批量删除全按文件名走（collectCascadeIds(fn)），
                // 而「没下过 / 已被空间清理回收」的历史记录磁盘上根本没有文件 → 那边删不掉；
                // 管理页又只列已下载文件，这些条目在页面上根本看不见，只能一条条点 ✕。
                // 安全口径：只删**没有对应文件**的记录；有文件的直接跳过并回报，
                // 绝不「顺手把用户的视频文件也删了」。收藏不额外保护（用户主动勾选即同意，
                // 与既有 /api/deletefull 级联删记录的口径一致），但预览会报出收藏条数。
                String rawIds = rawParam(query, "ids");
                List<String> ids = RecordBatch.parseIds(rawIds);
                if (ids.isEmpty()) {
                    sendJson("{\"ok\":false,\"msg\":\"缺少 id 或 id 非法\"}");
                    return;
                }
                List<String> found = new ArrayList<String>();
                Set<String> withFile = new HashSet<String>();
                int favCount = 0;
                JSONArray titles = new JSONArray();
                JSONArray skipTitles = new JSONArray();
                for (int i = 0; i < ids.size(); i++) {
                    String rid = ids.get(i);
                    JSONObject rec = store.find(rid);
                    if (rec == null) continue;          // 记录已不存在 → 忽略
                    found.add(rid);
                    String title = rec.optString("title", "");
                    File f = new File(dlDir, recFileName(rec));
                    boolean has = f.isFile() && f.length() > 0;
                    if (has) {
                        withFile.add(rid);
                        try { skipTitles.put(title); } catch (Exception ignored) {}
                    } else {
                        try { titles.put(title); } catch (Exception ignored) {}
                        if (rec.optBoolean("favorite", false)) favCount++;
                    }
                }
                List<String> del = RecordBatch.deletable(found, withFile);
                // build 162（v37 P1-05）：sig 改为 v2 —— 绑「所选集合的 id+uuid」+「实际可删集合」：
                // 预览后集合身份变了 / 可删集合变大 → 409；某条在这期间刚好下载完成（可删变小）→ 自动跳过。
                String sig = recordBatchSig(found, del);
                if (path.equals("/api/recordbatchpreview")) {
                    sendJson("{\"ok\":true,\"count\":" + del.size()
                            + ",\"titles\":" + titles.toString()
                            + ",\"favCount\":" + favCount
                            + ",\"skipCount\":" + withFile.size()
                            + ",\"skipTitles\":" + skipTitles.toString()
                            + ",\"sig\":" + JSONObject.quote(sig) + "}");
                    return;
                }
                String expectSig = param(query, "sig");
                if (expectSig.isEmpty() || checkRecordBatchSig(expectSig, sig) != 0) {
                    sendJson("{\"ok\":false,\"code\":409,\"needRefresh\":true,"
                            + "\"msg\":\"删除范围已变化，请重新确认后再删除\"}");
                    return;
                }
                if (del.isEmpty()) {
                    sendJson("{\"ok\":true,\"deleted\":0,\"skipCount\":" + withFile.size()
                            + ",\"msg\":\"没有可删除的记录（选中的都已有对应文件）\"}");
                    return;
                }
                for (String rid : del) cancelJob(rid);
                // build 141 (P3-D): 记录删掉后必须同步收尾 job 状态与 .part 残留，
                // 否则 /api/jobs 里留着永远不动的任务、磁盘上留着删不掉的半成品。
                // 文件名要在 deleteIds 之前取——删完就查不到记录了。
                List<String> delNames = new ArrayList<String>();
                for (int i = 0; i < del.size(); i++) {
                    JSONObject rec = store.find(del.get(i));
                    if (rec != null) delNames.add(new File(recFileName(rec)).getName());
                }
                int n = store.deleteIds(del);
                // 与 performBatchCascadeDelete / ensureSpace 同口径：只有真删掉记录（n>0）才收尾。
                // deleteIds 落盘失败会整体回滚并返回 0，此时记录仍在，job 状态必须留着。
                if (n > 0) {
                    for (String rid : del) jobs.remove(rid);
                    for (String fn : delNames) cleanupPartFiles(fn);
                }
                Log.i("CastList", "record batch delete: " + n + " records, skipped "
                        + withFile.size() + " (has file)");
                sendJson("{\"ok\":" + (n > 0) + ",\"deleted\":" + n
                        + ",\"skipCount\":" + withFile.size()
                        + ",\"msg\":\"已删除 " + n + " 条历史记录"
                        + (withFile.isEmpty() ? "" : "，跳过 " + withFile.size() + " 条（已有对应文件）") + "\"}");

            } else if (path.equals("/api/deletebatch")) {
                // build 86: 旧版文件-only 批删，保留给旧页面/手工调用；管理页已改用
                // deletebatchpreview + deletebatchfull（级联删历史）。临时文件一律拒绝。
                // HHZ.3 D1: 必须取**原始未解码**参数再逐项解码一次。
                // 旧实现用 param()（内部已 urlDecode 一次）后再逐项 urlDecode，等于解码两次：
                // 前端 encodeURIComponent("A+B.mp4") = "A%2BB.mp4" → 第一次解码得 "A+B.mp4"
                // → 第二次解码把 "+" 变空格 → 实际删掉的是 "A B.mp4"（未选中的文件）。
                String names = rawParam(query, "names");
                int ok = 0, fail = 0;
                if (!names.isEmpty()) {
                    for (String enc : names.split("\\|")) {
                        if (enc.isEmpty()) continue;
                        String n = new File(urlDecode(enc)).getName();
                        if (isTransientFile(n)) { fail++; continue; }
                        File f = new File(dlDir, n); // getName 防路径穿越
                        boolean del = f.exists() && f.isFile() && f.delete();
                        if (del) clearPartial(n); // build 157 (v37 P1-07): 成品删了，完整性标记跟着删
                        if (del) ok++; else fail++;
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
                // build 169（v38 P2-03）：load 失败时绝不导出空数组 []（会被当成「空片库备份」覆盖原件）
                if (store.isLoadFailed()) {
                    sendJsonStatus(409, "Conflict",
                            "{\"ok\":false,\"code\":\"store_not_loaded\",\"msg\":\"索引文件未能载入（超过 16MB 或损坏），"
                                    + "未导出任何记录；原文件保留且未被修改。请下载原文件备份后再处理。\"}");
                } else {
                    // 正常空库仍输出 []；save 超限（readonly）导出内存中已载入的快照
                    sendJson(store.all().toString());
                }

            } else if (path.equals("/api/exportraw")) {
                // build 169（v38 P2-03）：只读流式下载索引原件（仅只读/加载失败状态开放，不改原件不落副本）
                serveExportRaw();

            } else if (path.equals("/api/sysinfo")) {
                // v19: 系统实时信息（CPU / 内存 / 温度 / 负载），供设备状态页展示
                sendJson(sysInfoJson().toString());

            } else if (path.equals("/api/installstatus")) {
                // v27: 查询 APK 安装结果；v5 P3-1: 带 reqId 时返回对应请求，避免多客户端串线
                String wantReq = param(query, "reqId");
                // v7 P3-2: 查询是唯一持续发生的操作——卡在 installing/confirm 且无后续广播的
                // 条目只能靠这里触发淘汰，否则 30 分钟超时永远不会被执行。
                trimInstallStatusMap();
                JSONObject js;
                JSONObject hit = wantReq.isEmpty() ? null : installStatusMap.get(wantReq);
                if (hit != null) {
                    // v5 P3-1: 复制一份再附加字段——直接改 map 内的 JSONObject 是共享可变状态，
                    // 并发查询 + Receiver 回写时 JSONObject 内部 HashMap 并非线程安全。
                    js = new JSONObject();
                    try {
                        js.put("status", hit.optString("status"));
                        js.put("name", hit.optString("name"));
                        js.put("reqId", hit.optString("reqId"));
                    } catch (Exception ignored) {}
                } else {
                    js = new JSONObject();
                    try {
                        if (!wantReq.isEmpty()) {
                            // v7 P2-4: 带 reqId 未命中（TTL 过期 / 进程重启 / 旧页面传了过期 id），
                            // 绝不回退 lastInstallStatus——那是"最近一次"的全局结果，可能是别人的。
                            // 返回 unknown + 原 reqId，让前端提示"结果已过期"，不串线。
                            js.put("status", "unknown");
                            js.put("reqId", wantReq);
                            js.put("expired", true);
                        } else {
                            // 无 reqId：保持老链路兼容，返回最近一次结果。
                            js.put("status", lastInstallStatus);
                            js.put("name", lastInstallName);
                            js.put("reqId", lastInstallReqId); // v4 P3-14
                        }
                    } catch (Exception ignored) {}
                }
                try {
                    // 附加手机包上传状态供前端区分两类失败（不覆盖 status 字段，保持兼容）
                    js.put("mobileUploadStatus", lastMobileUploadStatus);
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
                // 复审 P3-10(v3): 原实现只要 on 不是 "0" 就开 ADB（?on= / ?on=abc 都会开）。
                // 收紧为只接受明确的开启值；其余一律视为关闭，避免误触/畸形请求开 ADB。
                boolean enable = "1".equals(on) || "true".equalsIgnoreCase(on);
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
                // UI-4: 公共样式表；v4 P3-7 静态资源短缓存
                serveAsset("ui/panel.css", "text/css; charset=utf-8", true);
            } else if (path.equals("/ui/panel.js")) {
                // UI-4: 公共 JS（GET 协议函数体）；v4 P3-7 静态资源短缓存
                serveAsset("ui/panel.js", "application/javascript; charset=utf-8", true);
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
                            if (!THEME_KEYS.contains(k) || !isHexColor(v))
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
                // build 147 (OPT-05): qr.js 是随 APK 发布、运行中不变的静态资源，走现有的 ETag + max-age=300
                // 短缓存（URL 已带 ?v={{BUILD_NO}}，升级 APK 后必然重取）——原先每次打开/刷新页面都全量下发 56KB
                serveAsset("qr.js", "application/javascript; charset=utf-8", true);

            } else if (path.equals("/api/resetmobile")) {
                // v33: 删掉网页上传的覆盖包，恢复使用 TV 版内置手机版 APK
                File ov = mobileOverride();
                boolean ok = !ov.exists() || ov.delete();
                sendJson("{\"ok\":" + ok + ",\"msg\":\"已恢复使用内置版\"}");

            } else if (path.equals("/favicon.ico") || path.equals("/favicon.png")) {
                // build 79: 网站图标直接用 APP 图标（assets/favicon.png = res/mipmap-xxxhdpi/ic_launcher.png）。
                // 浏览器自动请求 /favicon.ico；显式 <link rel="icon"> 走 /favicon.png，两者同一份字节。
                serveAsset("favicon.png", "image/png", true);

            } else {
                send(page("电视果投屏列表", listHtml()), "text/html; charset=utf-8");
            }
        }

        /**
         * build 119: NOTIFY /upnp-cb — 接收本机 DLNA 服务推送的 UPnP 事件。
         *
         * 实测报文（电视果6(428) / DLNA 39630）：
         *   NOTIFY /upnp-cb HTTP/1.1
         *   NT: upnp:event / NTS: upnp:propchange / SID: uuid:… / SEQ: n / Content-Length: 742
         *   正文 <propertyset><property><LastChange>&lt;Event …&gt;…&lt;/Event&gt;</LastChange>
         *
         * 事件里**没有** CurrentTrackURI，只有 TransportState / CurrentTrackDuration /
         * RelativeTimePosition 等 → 只当触发器，转给 DlnaLocator 由 Poller 立即拉一次 GetMediaInfo。
         *
         * 必须回 200，否则服务会重试；正文上限 64KB（实测 742B）防止异常大包。
         */
        private void routeNotify(String path, InputStream in) throws IOException {
            if (!path.equals(DlnaLocator.CALLBACK_PATH)) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            long len = 0;
            String cl = headers.get("content-length");
            try { if (cl != null) len = Long.parseLong(cl.trim()); } catch (Exception ignored) {}
            if (len < 0 || len > 64L * 1024) {
                Log.w("CastList", "upnp notify: bad content-length " + cl);
                send("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            String body = "";
            if (len > 0) {
                byte[] buf = new byte[(int) len];
                int off = 0;
                while (off < len) {
                    int n = in.read(buf, off, (int) len - off);
                    if (n <= 0) break;
                    off += n;
                }
                if (off < len) {
                    Log.w("CastList", "upnp notify: body truncated " + off + "/" + len);
                }
                body = new String(buf, 0, off, "UTF-8");
            }
            // 先回 200 再处理：解析异常不能让服务陷入重试
            send("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            try {
                DlnaLocator.get(ctx).onNotifyBody(body);
            } catch (Exception e) {
                Log.w("CastList", "upnp notify handle: " + e.getMessage());
            }
        }

        /**
         * v27: POST /api/installapk — 从电脑上传 APK 二进制流并安装。
         * 请求体是裸 APK 字节（Content-Type: application/octet-stream），
         * 文件名放 query 的 name 参数里。上传后写临时文件，交给 PackageInstaller 静默安装。
         */
        private void routePost(String path, String query, InputStream in) throws IOException {
            // v7 P3-7: 清理从"每次 POST 入口无条件全目录扫描"改为"仅在命中上传分支时清"——
            // 404 / 其它 POST 不再为每个请求扫 cache/apk_upload + filesDir。24h 阈值保持不变。
            if (path.equals("/api/uploadmobile")) {
                cleanupStaleUploads();
                // v33: 电脑端上传新版手机版 APK，覆盖内置包（不用重编 TV 版）
                handleUploadMobile(in);
                return;
            }
            if (!path.equals("/api/installapk")) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            cleanupStaleUploads(); // v7 P3-7: installapk 分支命中才清
            // 复审 P2-12(v3): param() 内部已 urlDecode 一次，这里再解会造成文件名含字面 %xx 时二次解码。
            // 改用 rawParam() 取原始值后只解一次，与 /api/deletebatch 一致。
            String name = urlDecode(rawParam(query, "name"));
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
            // v4 P2-4: 唯一临时名——并发上传时各自独立，避免 A 校验/安装的是 B 的内容。
            File tmp = File.createTempFile("upload-", ".apk", tmpDir);
            socket.setSoTimeout(60000); // 上传大文件放宽读超时
            long remain = total;
            FileOutputStream fos = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            // v5 P2-7: 读循环/写盘异常时删除本次临时文件，避免 cache/apk_upload 残留大文件
            try {
                while (remain > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remain));
                    if (n < 0) break;
                    fos.write(buf, 0, n);
                    remain -= n;
                }
            } catch (IOException e) {
                setInstallResult("fail:upload_io", name); // v11-P3-3: 先写状态，再守卫式 close
                tmp.delete();
                try { fos.close(); } catch (Exception ignored) {}
                try { sendJson("{\"ok\":false,\"msg\":\"上传中断\"}"); } catch (Exception ignored) {} // v12: 返回 JSON（HTTP 200 + ok:false）
                return;
            }
            try {
                fos.close();
            } catch (IOException e) {
                tmp.delete();
                setInstallResult("fail:upload_io", name); // v12-P3-2: 成功路径 close 失败也写状态
                try { sendJson("{\"ok\":false,\"msg\":\"写入失败\"}"); } catch (Exception ignored) {} // v12: 返回 JSON（HTTP 200 + ok:false）
                return;
            }
            if (tmp.length() != total) {
                tmp.delete();
                sendJson("{\"ok\":false,\"msg\":\"上传不完整，期望 " + total + " 实际 " + tmp.length() + "\"}");
                return;
            }
            // v4 P1-2: 若上传的是本应用包名，必须与当前运行 APK 同签名，否则拒绝。
            // 其它包名保持原行为（PackageInstaller 会弹系统确认框，由用户在 TV 上确认）。
            String upPkg = apkPackageName(tmp);
            // v5 P1-3: 包名解析失败不再静默跳过自包名校验——与手机包链路「读不到就拒绝」一致
            if (upPkg == null) {
                tmp.delete();
                setInstallResult("harden_install:package_unreadable", name);
                Log.w("CastList", "installapk: package unreadable, refuse");
                sendJson("{\"ok\":false,\"msg\":\"无法解析 APK 包名，拒绝安装\"}");
                return;
            }
            if (ctx.getPackageName().equals(upPkg)) {
                String selfSign = selfSignSha256();
                String upSign = apkSignSha256(tmp);
                if (selfSign == null || upSign == null || !selfSign.equals(upSign)) {
                    tmp.delete();
                    String reason = (selfSign == null || upSign == null)
                            ? "harden_install:sign_unreadable" : "harden_install:sign_mismatch";
                    setInstallResult(reason, name);
                    Log.w("CastList", "installapk: " + reason + " for self package");
                    sendJson("{\"ok\":false,\"msg\":\"本应用升级包签名校验失败，拒绝安装\"}");
                    return;
                }
            }
            lastInstallName = name;
            lastInstallReqId = java.util.UUID.randomUUID().toString();
            lastInstallStatus = "installing";
            // v5 P3-1: 登记活跃 reqId，Receiver 回调把结果写到对应条目
            activeInstallReqId = lastInstallReqId;
            JSONObject installing = new JSONObject();
            try {
                installing.put("status", "installing");
                installing.put("name", name);
                installing.put("reqId", lastInstallReqId);
                installing.put("ts", System.currentTimeMillis()); // v6 P3-5
            } catch (Exception ignored) {}
            installStatusMap.put(lastInstallReqId, installing);
            // v6 P3-5: 按时间淘汰最旧 / 已完成条目 TTL，不再 clear() 全部丢掉其它客户端的结果
            trimInstallStatusMap();
            // 交给 PackageInstaller，异步回调写 lastInstallStatus
            String err = installApk(tmp);
            if (err != null) {
                tmp.delete(); // v5 P2-7: 提交失败也删除临时文件
                lastInstallStatus = "fail:" + err;
                setInstallResult(lastInstallStatus, name); // 同步更新 reqId 条目
                activeInstallReqId = "";
                sendJson("{\"ok\":false,\"msg\":" + JSONObject.quote(String.valueOf(err)) + "}");
                return;
            }
            JSONObject okJs = new JSONObject();
            try {
                okJs.put("ok", true);
                okJs.put("msg", "已上传，正在安装 " + name);
                okJs.put("reqId", lastInstallReqId); // v4 P3-14
            } catch (Exception ignored) {}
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
                setMobileUploadStatus("fail:size"); // v5 P3-1: 早期拒绝也上报状态，保持通道对称
                sendJson("{\"ok\":false,\"msg\":\"文件大小无效或超过 100MB\"}");
                return;
            }
            File out = mobileOverride();
            // v4 P2-4: 唯一临时名，并发上传各自独立；校验与发布都针对本次请求的 tmp。
            File tmp = File.createTempFile("mobile-upload-", ".apk", ctx.getFilesDir());
            socket.setSoTimeout(60000); // 上传放宽读超时
            FileOutputStream fos = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            long remain = total;
            // v5 P2-7: 读循环/写盘异常时删除本次临时文件
            try {
                while (remain > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remain));
                    if (n < 0) break;
                    fos.write(buf, 0, n);
                    remain -= n;
                }
            } catch (IOException e) {
                setMobileUploadStatus("fail:io"); // v11-P3-3: 先写状态，再守卫式 close
                tmp.delete();
                try { fos.close(); } catch (Exception ignored) {}
                try { sendJson("{\"ok\":false,\"msg\":\"上传中断\"}"); } catch (Exception ignored) {} // v12: 返回 JSON（HTTP 200 + ok:false）
                return;
            }
            try {
                fos.close();
            } catch (IOException e) {
                tmp.delete();
                setMobileUploadStatus("fail:io"); // v12-P3-2: 成功路径 close 失败也写状态
                try { sendJson("{\"ok\":false,\"msg\":\"写入失败\"}"); } catch (Exception ignored) {} // v12: 返回 JSON（HTTP 200 + ok:false）
                return;
            }
            if (tmp.length() != total) {
                tmp.delete();
                setMobileUploadStatus("fail:incomplete"); // v5 P3-1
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
                setMobileUploadStatus("fail:not_apk"); // v5 P3-1
                sendJson("{\"ok\":false,\"msg\":\"不是有效的 APK（缺少 PK 文件头）\"}");
                return;
            }
            // 复审 P1-1(v3) + v4 P1-2: 硬校验包名 + 签名摘要；签名任一读不到直接拒绝，
            // 不再降级为「只校包名」（v4 认为同包名任意 APK 仍可让扫码用户装到假包）。
            String upPkg = apkPackageName(tmp);
            if (!MOBILE_PKG.equals(upPkg)) {
                tmp.delete();
                setMobileUploadStatus("fail:pkg_mismatch"); // v5 P3-1
                sendJson("{\"ok\":false,\"msg\":\"APK 包名不匹配，拒绝覆盖手机版\"}");
                return;
            }
            String baseSign = builtinMobileSign();
            String upSign = apkSignSha256(tmp);
            // v4 P1-2: 不再静默降级为「只校包名」。签名基线/上传签名任一读不到即拒绝，
            // 并在 installstatus 暴露明确错误码（harden_sign:<哪一侧>），方便远程定位。
            if (baseSign == null || upSign == null) {
                tmp.delete();
                String which = (baseSign == null ? "baseline" : "upload");
                String err = "harden_sign:" + which;
                setMobileUploadStatus(err); // v5 P3-1: 手机包失败不再污染 APK 安装状态
                Log.w("CastList", "uploadmobile: " + err + " (refuse, no downgrade)");
                sendJson("{\"ok\":false,\"msg\":\"无法校验 APK 签名（" + which + "），拒绝覆盖；请用内置包或升级 TV 端\"}");
                return;
            }
            if (!baseSign.equals(upSign)) {
                tmp.delete();
                setMobileUploadStatus("harden_sign:mismatch"); // v5 P3-1
                sendJson("{\"ok\":false,\"msg\":\"APK 签名与内置手机版不一致，拒绝覆盖\"}");
                return;
            }
            // v5 P1-3: versionCode 单调校验，拒绝降级（合法签名 + 旧版本 = 降级攻击面）。
            // 基线取当前覆盖包（若存在），否则取 assets 内置包；读不到基线时放行（避免误伤合法升级，签名已硬校验兜底）。
            int upVc = apkVersionCode(tmp);
            int baseVc = -1;
            File ovNow = mobileOverride();
            if (ovNow != null && ovNow.exists()) baseVc = apkVersionCode(ovNow);
            if (baseVc < 0) {
                File bi = null;
                try {
                    byte[] data = readAsset("mobile.apk");
                    if (data != null && data.length > 0) {
                        bi = File.createTempFile("mobile_builtin_vc", ".apk", ctx.getCacheDir());
                        FileOutputStream fo = new FileOutputStream(bi);
                        fo.write(data); fo.close();
                        baseVc = apkVersionCode(bi);
                    }
                } catch (Exception ignored) {
                } finally {
                    if (bi != null) try { bi.delete(); } catch (Exception ignored) {}
                }
            }
            if (upVc >= 0 && baseVc >= 0 && upVc < baseVc) {
                tmp.delete();
                setMobileUploadStatus("harden_version:downgrade");
                Log.w("CastList", "uploadmobile: reject downgrade " + upVc + " < " + baseVc);
                sendJson("{\"ok\":false,\"msg\":\"拒绝降级：上传包 versionCode " + upVc
                        + " 小于当前 " + baseVc + "\"}");
                return;
            }
            // v6 P2-4: 状态 ok 必须在 renameTo 成功之后置——原实现先置 ok 再 rename，
            // rename 失败（跨分区/目标占用/权限）时接口返回失败，但状态通道已是 ok，
            // 轮询方会误以为覆盖成功。失败改写 fail:rename，旧包保持不变。
            // v4 P2-4: 不再先删旧包——Android/Linux 的 renameTo 覆盖是原子的，
            // 先删失败会让用户「刚上传的包没了」，还退回内置包。
            if (!tmp.renameTo(out)) {
                tmp.delete();
                setMobileUploadStatus("fail:rename");
                sendJson("{\"ok\":false,\"msg\":\"写入覆盖包失败，旧包保持不变\"}");
                return;
            }
            setMobileUploadStatus("ok");
            Log.i("CastList", "mobile APK overridden: " + total + " bytes");
            sendJson("{\"ok\":true,\"msg\":\"已更新手机版 APK（" + total + " 字节）\",\"size\":" + total + "}");
        }

        /** 复审 P1-1(v3): 读 APK 包名；失败返回 null。 */
        private String apkPackageName(File apk) {
            try {
                android.content.pm.PackageInfo pi = ctx.getPackageManager()
                        .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
                return pi == null ? null : pi.packageName;
            } catch (Exception e) {
                return null;
            }
        }

        /** v5 P1-3: 读 APK versionCode；失败返回 -1（调用方据此决定放行还是拒绝）。 */
        private int apkVersionCode(File apk) {
            try {
                android.content.pm.PackageInfo pi = ctx.getPackageManager()
                        .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
                if (pi == null) return -1;
                return pi.versionCode; // API 28 起 deprecated，但仍可读且 minSdk 21 兼容
            } catch (Exception e) {
                return -1;
            }
        }

        /** 复审 P1-1(v3): 读 APK 签名证书 SHA-256（首个签名），失败返回 null。 */
        private String apkSignSha256(File apk) {
            try {
                int flag = android.os.Build.VERSION.SDK_INT >= 28
                        ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                        : android.content.pm.PackageManager.GET_SIGNATURES;
                android.content.pm.PackageInfo pi = ctx.getPackageManager()
                        .getPackageArchiveInfo(apk.getAbsolutePath(), flag);
                if (pi == null) return null;
                android.content.pm.Signature[] sigs;
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    if (pi.signingInfo == null) return null;
                    sigs = pi.signingInfo.getApkContentsSigners();
                } else {
                    sigs = pi.signatures;
                }
                if (sigs == null || sigs.length == 0) return null;
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                md.update(sigs[0].toByteArray());
                byte[] digest = md.digest();
                StringBuilder sb = new StringBuilder();
                for (byte b : digest) sb.append(String.format("%02X", b & 0xff));
                return sb.toString();
            } catch (Exception e) {
                Log.w("CastList", "apkSignSha256: " + e.getMessage());
                return null;
            }
        }

        /** v4 P1-2: 当前运行 TV 端 APK 的签名摘要——installapk 装本包名时用它比对。 */
        private String selfSignSha256() {
            try {
                int flag = android.os.Build.VERSION.SDK_INT >= 28
                        ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                        : android.content.pm.PackageManager.GET_SIGNATURES;
                android.content.pm.PackageInfo pi = ctx.getPackageManager()
                        .getPackageInfo(ctx.getPackageName(), flag);
                android.content.pm.Signature[] sigs;
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    if (pi.signingInfo == null) return null;
                    sigs = pi.signingInfo.getSigningCertificateHistory();
                } else {
                    sigs = pi.signatures;
                }
                if (sigs == null || sigs.length == 0) return null;
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                md.update(sigs[0].toByteArray());
                StringBuilder sb = new StringBuilder();
                for (byte b : md.digest()) sb.append(String.format("%02X", b & 0xff));
                return sb.toString();
            } catch (Exception e) {
                Log.w("CastList", "selfSignSha256: " + e.getMessage());
                return null;
            }
        }

        /** 复审 P1-1(v3): 基线签名——从 assets 内置正版 mobile.apk 读取一次并缓存。 */
        private String builtinMobileSign() {
            if (cachedBuiltinMobileSign != null) return cachedBuiltinMobileSign;
            File tmp = null;
            try {
                byte[] data = readAsset("mobile.apk");
                if (data == null || data.length == 0) return null;
                tmp = File.createTempFile("mobile_builtin", ".apk", ctx.getCacheDir());
                FileOutputStream fo = new FileOutputStream(tmp);
                fo.write(data);
                fo.close();
                cachedBuiltinMobileSign = apkSignSha256(tmp);
            } catch (Exception e) {
                Log.w("CastList", "builtinMobileSign: " + e.getMessage());
            } finally {
                if (tmp != null) try { tmp.delete(); } catch (Exception ignored) {}
            }
            return cachedBuiltinMobileSign;
        }

        /** 关闭流但不抛异常（finally 统一收尾用）。注意：Handler 是非静态内部类，方法不能带 static */
        private void closeQuietly(Closeable c) {
            if (c == null) return;
            try { c.close(); } catch (Exception ignored) { }
        }

        /**
         * 用 PackageInstaller 静默安装 APK（电视果已 appops allow REQUEST_INSTALL_PACKAGES）。
         * 同包名同签名覆盖安装可免确认；装其它包名会弹系统确认框（Android 安全限制，网页绕不过）。
         * 返回 null 表示已提交，返回字符串表示失败原因。
         */
        private String installApk(File apk) {
            // v26 P4-1: session / out / fin 提到 try 之外，由 finally 统一收尾——
            // 写入中途抛异常（磁盘满 / APK 被删 / 读失败）时也能 abandon 掉残留会话。
            PackageInstaller.Session session = null;
            OutputStream out = null;
            FileInputStream fin = null;
            boolean committed = false;
            try {
                PackageInstaller pm = ctx.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                // 注：setRequireUserAction / USER_ACTION_DUMMY 在部分 android.jar 版本不存在，
                // 为兼容编译环境这里不调用；同签名覆盖安装默认仍可免确认
                int sessionId = pm.createSession(params);
                session = pm.openSession(sessionId);
                out = session.openWrite("base.apk", 0, apk.length());
                fin = new FileInputStream(apk);
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = fin.read(buf)) > 0) out.write(buf, 0, n);
                fin.close();
                fin = null;
                session.fsync(out);
                out.close();
                out = null;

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
                committed = true;
                session.close();
                session = null;
                Log.i("CastList", "APK install submitted: " + apk.length() + "B");
                return null;
            } catch (Exception e) {
                Log.w("CastList", "installApk: " + e.getMessage());
                return e.getMessage();
            } finally {
                // v26 P4-1: 原实现写入中途抛异常（磁盘满 / APK 被删 / 读失败）时
                // fin / out / session 全都不关、也没有 abandon——残留 session 占着
                // PackageInstaller 配额，反复失败后后续安装直接报错，要重启系统服务才恢复。
                closeQuietly(fin);
                closeQuietly(out);
                if (session != null) {
                    try {
                        // 已 commit 的会话不能再 abandon（会抛 IllegalStateException）
                        if (!committed) session.abandon();
                    } catch (Exception ignored) { }
                    try { session.close(); } catch (Exception ignored) { }
                }
            }
        }

        /**
         * SSE（Server-Sent Events）订阅：建立长连接，只有数据指纹变化时才推送新 HTML 片段。
         * 浏览器用 EventSource 接收，仅替换列表容器，不再每 5 秒整页 reload。
         * 每 15 秒发一次心跳注释，防止中间设备断开空闲连接。
         */
        private void serveEvents(boolean light) throws IOException {
            // v4 P3-6: HEAD 不进 SSE 长循环——只返回头、正文 0 字节，立即关闭。
            // 否则 curl -I / 链接检查器会挂到首次心跳，还白占一个 Handler 线程。
            if (headOnly) {
                socket.getOutputStream().write(("HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/event-stream; charset=utf-8\r\n"
                        + "Cache-Control: no-cache\r\n"
                        + "Content-Length: 0\r\n"
                        + "Connection: close\r\n\r\n").getBytes("UTF-8"));
                socket.getOutputStream().flush();
                return;
            }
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
                    String data = light ? "1" : listBodyHtml(fp).replace("\n", ""); // v26 P4-4: 按指纹命中渲染缓存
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
            // build 148 (OPT-14): 一次遍历 jobs 同时拼 j/r 两段（原先遍历两遍），
            // r 段放到 d/resume 之后追加以保持输出字符串与旧实现逐字节一致。
            StringBuilder rs = new StringBuilder();
            for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
                // CR-06: 同步读，且不分配快照对象（指纹每秒每连接调用一次）
                sb.append(",j").append(e.getKey()).append("=").append(jobStatus(e.getValue()));
                rs.append(",r").append(e.getKey()).append("=")
                  .append(jobRetrying(e.getValue())); // CR-06: 同步读
            }
            // build 57: freeBytes() 会随系统日志/缓存每秒波动，若放进指纹会让三页无数据变化也反复重绘；
            // 收藏变化已包含在 Store.revision() 中，无需再 O(N) 统计 favoriteCount()。
            // v20 P3-9: 指纹不再每秒 listFiles+length（三页面标签 = 每秒三次目录扫描）。
            // 新增/删除/发布都会改目录 mtime，用它代替文件数：空目录扫盘为零，灵敏度等价。
            sb.append(",d=").append(dlDir.lastModified());
            sb.append(",resume=").append(store.isResumeOnBoot()); // v16: 开关变化也触发 SSE 同步多标签页
            // build 169（v38 P2-03）：索引三态（ok/readonly/load_failed）进入指纹——
            // 状态切换时列表主体（导出按钮/横幅）与 SSE 同步刷新，避免缓存回放旧按钮。
            sb.append(",st=").append(store.isLoadFailed() ? 2 : (!store.isWritable() ? 1 : 0));
            // v18: 只把"重试中"这种低频状态变化纳入指纹（避免每秒网速变化都重绘主页 DOM）。
            //      实时进度由轻量 /api/jobs 更新（build 61 起），不依赖 SSE。
            sb.append(rs);
            return sb.toString();
        }

        /** 边下边放播放页：HTML5 video 走 /file/xxx?inline=1，支持拖动进度条（Range）
         *  UI-3 build 55: 仿 1.1 play.html 增强——返回链接 / eyebrow / 大标题 / playsinline+preload /
         *  状态提示（播放失败 notice）/ 下载+复制播放地址按钮组 / readonly 直链输入框（focus 全选、复制降级）。
         *  红线：我们全是 mp4，TYPE 恒 MP4；esc(name) / urlEncode(name) 保留；接口/协议/DOM 结构不动。 */
        /** UI-4: 播放页在 assets/ui/play.html；title 仍必须 esc（name 来自 URL 路径）。 */
        private void servePlayPage(String name) throws IOException {
            // build 157（v37 P1-07）：完整性未验证的文件不给播放页（与 /file/ 409 同口径）
            if (isPartialNow(new File(name).getName())) {
                send(page("完整性未验证", "<h2>完整性未验证</h2><p>该文件尚未通过完整性校验，已禁用播放。</p>"
                        + "<p>请返回 <a href=\"/\">播放列表</a> 点「↻ 重试补全」。</p>"),
                        "text/html; charset=utf-8");
                return;
            }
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
            // P3-2: 直链与列表/WebDAV 同口径——.part/.restart/.old 一律 404，不暴露半成品
            if (isTransientFile(new File(name).getName())) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            if (!f.exists() || !f.isFile()) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            // build 157（v37 P1-07）：完整性未验证（磁盘标记 <file>.partial 或内存 job=partial）→
            // 与收藏页 / 手机端同一判断：/file/ 与 /dav/ 都不给播、不给下，统一回 409。
            if (isPartialNow(f.getName())) {
                byte[] pb = "该文件完整性未验证，已禁用播放/下载；请在播放列表点「重试补全」".getBytes("UTF-8");
                send("HTTP/1.1 409 Conflict\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                        + pb.length + "\r\nConnection: close\r\n\r\n");
                if (!headOnly) socket.getOutputStream().write(pb);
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
            // v20 P2-2b: 服务中计数——ensureSpace() 不得删正在播放/下载的文件
            String serveName = f.getName();
            servingFilesAdd(serveName); // v26 P4-7：按并发计数登记（同名多连接）
            RandomAccessFile raf = null;
            try {
            // inline=1 时浏览器内联播放（/play/ 页用）；否则 attachment 触发下载
            String disp = "1".equals(param(query, "inline")) ? "inline" : "attachment";
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(code).append(code == 206 ? " Partial Content" : " OK").append("\r\n");
            head.append("Content-Type: video/mp4\r\n");
            head.append("Accept-Ranges: bytes\r\n");
            // v12: RFC5987 编码——ASCII 回退名 + UTF-8 percent 编码名，解决中文文件名乱码
            String asciiName = NON_PRINTABLE_ASCII_PATTERN.matcher(name).replaceAll("_").replace("\"", "_");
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
            raf = new RandomAccessFile(f, "r");
            raf.seek(start);
            byte[] buf = new byte[262144];
            long left = length;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                os.write(buf, 0, n);
                left -= n;
            }
            } finally {
                // v21 P3-3: 客户端中断/写失败也必须关闭 RandomAccessFile，避免泄漏 fd 与 inode 引用
                if (raf != null) {
                    try { raf.close(); } catch (Exception ignored) {}
                }
                servingFilesRemove(serveName); // v26 P4-7：计数归零才移除
            }
        }

        // ===== v41 安全：CSRF 防护 =====
        /** 状态变更接口清单（读接口不拦，避免影响 SSE / 下载直链 / WebDAV） */
        private boolean isWriteApi(String path) {
            return path.equals("/api/download") || path.equals("/api/delete")
                    || path.equals("/api/deletefull") || path.equals("/api/deletebatch")
                    || path.equals("/api/deletebatchfull")
                    || path.equals("/api/recordbatch")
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
        /** v4 P2-2: 粗判是否为 IP 字面量。只有字面量才交给 InetAddress 规范化，
         *  主机名一律走白名单查表——绝不对其做 DNS 解析（那会重开 DNS Rebinding 口子）。 */
        private boolean looksLikeIpLiteral(String s) {
            if (s.indexOf(':') >= 0) return true; // IPv6（含冒号即按字面量处理）
            String[] parts = s.split("\\.", -1);
            if (parts.length != 4) return false;
            for (String p : parts) {
                if (p.isEmpty() || p.length() > 3) return false;
                int v = 0;
                for (int i = 0; i < p.length(); i++) {
                    char c = p.charAt(i);
                    if (c < '0' || c > '9') return false;
                    v = v * 10 + (c - '0');
                }
                // v5 P3-2: 严格校验 0-255。旧实现放行 999.999.999.999，
                // 会被 InetAddress.getByName 当域名做 DNS 解析，与"绝不解析任意 Host"相悖。
                if (v > 255) return false;
            }
            return true;
        }

        private boolean hostIsForeign() {
            String host = headers.get("host");
            if (host == null || host.isEmpty()) return false; // 无 Host 头 → 放行（老客户端）
            String raw = host.trim().toLowerCase(Locale.US);
            String addr;
            int port = PORT; // v4 P2-2: Host 不带端口视为 18090
            if (raw.startsWith("[")) {
                // IPv6 字面量：[fe80::1%25wlan0]:18090 / [::1]
                int close = raw.indexOf(']');
                if (close < 0) return true; // 畸形 → foreign
                addr = raw.substring(1, close);
                String rest = raw.substring(close + 1);
                if (rest.startsWith(":")) {
                    try { port = Integer.parseInt(rest.substring(1)); }
                    catch (Exception e) { return true; }
                } else if (!rest.isEmpty()) return true;
            } else {
                // 只有单个冒号才是端口分隔；裸 IPv6（fe80::1%25wlan0）有多个冒号
                int colon = raw.lastIndexOf(':');
                if (colon >= 0 && raw.indexOf(':') == colon) {
                    try { port = Integer.parseInt(raw.substring(colon + 1)); }
                    catch (Exception e) { return true; }
                    addr = raw.substring(0, colon);
                } else {
                    addr = raw;
                }
            }
            if (port != PORT) return true; // 带端口时必须等于 18090
            addr = addr.replace("%25", "%"); // 浏览器把 IPv6 scope 的 % 编成 %25
            int pct = addr.indexOf('%');
            if (pct > 0) addr = addr.substring(0, pct); // 剥离 scope 再比较
            return !isLocalDeviceHost(addr); // build 124: 身份判定抽成共用方法（sendFavPack 防注入复用）
        }

        /** build 124 (P3-1): addr 已去端口、去 scope。判定是否为本机合法身份
         *  （回环 / HOST_ALLOW_NAMES 白名单名 / 本机某网卡 IP 字面量）。
         *  共享给 hostIsForeign（写接口 DNS Rebinding 防线）与 sendFavPack
         *  （防 Host 头被插值进 PowerShell 造成脚本注入 / Rebinding）。 */
        private boolean isLocalDeviceHost(String addr) {
            if ("localhost".equals(addr) || "127.0.0.1".equals(addr) || "::1".equals(addr)) return true;
            if (!looksLikeIpLiteral(addr)) {
                return HOST_ALLOW_NAMES.contains(addr); // 显式白名单，不解析 DNS
            }
            try {
                java.net.InetAddress target = java.net.InetAddress.getByName(addr);
                java.util.Enumeration<java.net.NetworkInterface> ifs =
                        java.net.NetworkInterface.getNetworkInterfaces();
                while (ifs.hasMoreElements()) {
                    java.util.Enumeration<java.net.InetAddress> addrs =
                            ifs.nextElement().getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        String ha = addrs.nextElement().getHostAddress();
                        int hp = ha.indexOf('%');
                        if (hp > 0) ha = ha.substring(0, hp); // 本机地址也去 scope
                        if (target.equals(java.net.InetAddress.getByName(ha))) return true;
                    }
                }
            } catch (Exception ignored) {}
            return false;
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
                    // v5 P3-2: 原 host.split(":")[0] 对 IPv6（[::1]:18090）取到 "["，
                    // 与 Origin 的 [::1] 不匹配而误挡。改用与 hostIsForeign 一致的 IPv6 感知解析。
                    String rawHost = host.trim().toLowerCase(Locale.US);
                    String hh;          // Host 的 host 部分
                    int hp = 80;        // Host 端口，缺省按 80
                    if (rawHost.startsWith("[")) {
                        int close = rawHost.indexOf(']');
                        if (close < 0) return true; // 畸形 → 拦
                        hh = rawHost.substring(1, close);
                        String rest = rawHost.substring(close + 1);
                        if (rest.startsWith(":")) {
                            try { hp = Integer.parseInt(rest.substring(1).trim()); }
                            catch (NumberFormatException nfe) { return true; }
                        } else if (!rest.isEmpty()) return true;
                    } else {
                        int colon = rawHost.lastIndexOf(':');
                        // 只有单个冒号才是端口分隔；裸 IPv6 有多个冒号，整体当 host
                        if (colon >= 0 && rawHost.indexOf(':') == colon) {
                            hh = rawHost.substring(0, colon);
                            try { hp = Integer.parseInt(rawHost.substring(colon + 1).trim()); }
                            catch (NumberFormatException nfe) { return true; }
                        } else {
                            hh = rawHost;
                        }
                    }
                    // IPv6 scope（%25 / %）两边都剥离再比较
                    hh = stripScope(hh);
                    oh = stripScope(oh);
                    if (!oh.equals(hh)) return true;
                    // 端口：Origin 缺省按协议默认端口（http=80 / https=443），
                    // Host 缺省端口则视为 80（浏览器访问 18090 时一定带端口）。
                    int op = ou.getPort() != -1 ? ou.getPort()
                            : ("https".equalsIgnoreCase(ou.getProtocol()) ? 443 : 80);
                    if (op != hp) return true;
                    // 协议：本服务只跑明文 HTTP，https 的同 host 页面也视为跨站
                    if (!"http".equalsIgnoreCase(ou.getProtocol())) return true;
                } catch (Exception e) { return true; }
            }
            return false;
        }

        /** v5 P3-2: 剥离 IPv6 scope（%25xxx / %xxx），供 Origin/Host 比对统一口径。
         *  v6 P3-1: 同时剥离首尾方括号——URL.getHost() 对 IPv6 字面量返回 "[::1]"，
         *  而 Host 头解析分支已去括号得 "::1"，不去括号会导致 oh.equals(hh) 失败、
         *  通过 IPv6 访问管理页时所有写操作被 403。IPv4 / 域名无方括号，不受影响。 */
        private String stripScope(String addr) {
            if (addr == null) return "";
            String s = addr.replace("%25", "%");
            // 先剥方括号再剥 scope：若反过来，"[fe80::1%eth0]" 会先被截成 "[fe80::1"（首尾括号
            // 不再成对），方括号剥不掉，与 Host 侧已去括号的 "fe80::1" 仍不相等、写操作误挡 403。
            if (s.length() >= 2 && s.charAt(0) == '[' && s.charAt(s.length() - 1) == ']')
                s = s.substring(1, s.length() - 1);
            int pct = s.indexOf('%');
            if (pct > 0) s = s.substring(0, pct);
            return s;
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

        /** build 169（v38 P2-03）：带非 2xx 状态码的 JSON 响应（/api/export load 失败拒绝空导出）。 */
        private void sendJsonStatus(int code, String reason, String json) throws IOException {
            byte[] data = json.getBytes("UTF-8");
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
            head.append("Content-Type: application/json; charset=utf-8\r\n");
            head.append("Content-Length: ").append(data.length).append("\r\n");
            head.append("Cache-Control: no-store\r\n");
            head.append("X-Content-Type-Options: nosniff\r\n");
            head.append("Connection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("UTF-8"));
            if (!headOnly) os.write(data);
            os.flush();
        }

        /** build 169（v38 P2-03）：只读流式输出索引原件（64 KiB 分块；HEAD 只发头；绝不写盘/截断）。 */
        private void serveExportRaw() throws IOException {
            if (store.isWritable()) {
                // 正常可写状态不扩大接口面
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            File f = store.indexFilePath();
            if (f == null || !f.isFile()) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            long len = f.length();
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 200 OK\r\n");
            head.append("Content-Type: application/octet-stream\r\n");
            head.append("Content-Disposition: attachment; filename=\"cast_playlist.json\"\r\n");
            head.append("Content-Length: ").append(len).append("\r\n");
            head.append("Cache-Control: no-store\r\n");
            head.append("X-Content-Type-Options: nosniff\r\n");
            head.append("X-Frame-Options: DENY\r\n");
            head.append("Referrer-Policy: no-referrer\r\n");
            head.append("Connection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("UTF-8"));
            if (headOnly) { os.flush(); return; }
            InputStream is = new FileInputStream(f);
            try {
                byte[] buf = new byte[65536];
                long remain = len;
                while (remain > 0) {
                    int n = is.read(buf, 0, (int) Math.min(buf.length, remain));
                    if (n <= 0) break;
                    os.write(buf, 0, n);
                    remain -= n;
                }
            } finally {
                try { is.close(); } catch (Exception ignored) {}
            }
            os.flush();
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
            // P3-11: 安全响应头（nosniff / 防点击劫持 / Referrer-Policy），与无鉴权面配套
            head.append("X-Content-Type-Options: nosniff\r\n");
            head.append("X-Frame-Options: DENY\r\n");
            head.append("Referrer-Policy: no-referrer\r\n");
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
            // P3-11: 安全响应头（nosniff / 防点击劫持 / Referrer-Policy）
            head.append("X-Content-Type-Options: nosniff\r\n");
            head.append("X-Frame-Options: DENY\r\n");
            head.append("Referrer-Policy: no-referrer\r\n");
            if (extra != null) head.append(extra);
            head.append("Connection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("UTF-8"));
            if (!headOnly) os.write(data); // 复审 P2-1: HEAD /mobile.apk 只发头
            os.flush();
        }

        /** 读 assets 下的原始字节 */
        private byte[] readAsset(String name) {
            InputStream is = null;
            try {
                is = ctx.getAssets().open(name);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = is.read(b)) > 0) bos.write(b, 0, n);
                return bos.toByteArray();
            } catch (Exception e) {
                Log.w("CastList", "readAsset " + name + ": " + e.getMessage());
                return null;
            } finally {
                // v26 P4-8: 原实现只在正常路径关流，读中途抛异常（坏 APK / 内存压力）时
                // 流没关，只能等 GC 回收。统一在 finally 里关。
                closeQuietly(is);
            }
        }

        /** build 124 (P3-1): 把 Host 头解析成「可安全写入下载脚本」的 ip/port。
         *  只接受 isLocalDeviceHost 认可的身份（回环 / 白名单名 / 本机网卡 IP），
         *  port 必须是纯数字且等于 PORT；任一项不满足就回退 localIp()/PORT。
         *  确保 __IP__/__PORT__ 插值进 tvguo-favpull.ps1 时不可能含引号 / 分号，也不会指向外部主机。 */
        private String[] safeFavEndpoint() {
            String ip = localIp();
            String port = String.valueOf(PORT);
            String host = headers.get("host");
            if (host != null && !host.isEmpty()) {
                String raw = host.trim().toLowerCase(Locale.US);
                String addr = raw;
                int colon = raw.lastIndexOf(':');
                // 单个冒号才是 host:port 分隔；裸 IPv6（fe80::1）有多个冒号，整体当 host
                if (colon >= 0 && raw.indexOf(':') == colon) {
                    addr = raw.substring(0, colon);
                    String p = raw.substring(colon + 1).trim();
                    if (DIGITS_PATTERN.matcher(p).matches() && Integer.parseInt(p) == PORT) port = p;
                }
                addr = stripScope(addr);
                if (isLocalDeviceHost(addr)) ip = addr; // 校验通过才采用，否则回退 localIp()
            }
            if (ip.startsWith("[") && ip.endsWith("]")) ip = ip.substring(1, ip.length() - 1);
            return new String[]{ip, port};
        }

        /**
         * build 121: 收藏批量下载脚本包。
         * 产出 zip（双击启动器 + tvguo-favpull.ps1），把当前访问地址与端口固化进脚本，
         * 用户解压双击即可把收藏视频拉到脚本所在目录；纯只读，不删设备文件。
         * build 124 (P3-1): 地址/端口由 safeFavEndpoint 校验后取值，不再原样插值 Host 头。
         */
        private void sendFavPack() throws IOException {
            String[] ep = safeFavEndpoint();
            String ip = ep[0];
            String port = ep[1];
            byte[] ps1Tpl = readAsset("ui/tvguo-favpull.ps1");
            byte[] bat = readAsset("ui/favdl.bat");
            if (ps1Tpl == null || bat == null) {
                sendJson("{\"ok\":false,\"msg\":\"脚本资源缺失，请重装 APK\"}");
                return;
            }
            String ps1 = new String(ps1Tpl, "UTF-8")
                    .replace("__IP__", ip)
                    .replace("__PORT__", port);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ZipOutputStream zos = new ZipOutputStream(bos);
            try {
                zos.putNextEntry(new ZipEntry("收藏视频下载.bat"));
                zos.write(bat);
                zos.closeEntry();
                zos.putNextEntry(new ZipEntry("tvguo-favpull.ps1"));
                // PowerShell 5.1 需 BOM 才按 UTF-8 读中文；模板本身不带 BOM
                zos.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
                zos.write(ps1.getBytes("UTF-8"));
                zos.closeEntry();
            } finally {
                zos.close();
            }
            byte[] zip = bos.toByteArray();
            String utf8Name = urlEncode("收藏视频下载.zip").replace("+", "%20");
            String disp = "Content-Disposition: attachment; filename=\"favdownload.zip\""
                    + "; filename*=UTF-8''" + utf8Name + "\r\n";
            sendBytes(zip, "application/zip", disp);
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
            // P3-11: 安全响应头（nosniff / 防点击劫持 / Referrer-Policy）
            head.append("X-Content-Type-Options: nosniff\r\n");
            head.append("X-Frame-Options: DENY\r\n");
            head.append("Referrer-Policy: no-referrer\r\n");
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
            serveAsset(name, ctype, false);
        }

        /**
         * v4 P3-7: cacheable=true 时给静态资源加短时缓存（max-age=300）。
         * 只用于 /ui/panel.css、/ui/panel.js 这类随 APK 发布、运行中不变的资源；
         * 页面/接口仍走 no-cache，避免主题等动态内容被缓存。
         */
        private void serveAsset(String name, String ctype, boolean cacheable) throws IOException {
            byte[] data = readAsset(name);
            if (data == null) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            if (!cacheable) {
                sendBytes(data, ctype, null);
                return;
            }
            // v5 P3-11: 静态资源加 ETag（构建号 + 长度 + 内容哈希），
            // 升级 APK 后内容变 → ETag 变 → 浏览器重取，避免"新服务端 + 旧 panel.js"。
            String etag = "\"" + BUILD_TAG.replace(' ', '-') + "-" + data.length
                    + "-" + Integer.toHexString(Arrays.hashCode(data)) + "\"";
            String inm = headers.get("if-none-match");
            if (inm != null && inm.trim().equals(etag)) {
                send("HTTP/1.1 304 Not Modified\r\nETag: " + etag
                        + "\r\nCache-Control: public, max-age=300\r\nContent-Length: 0\r\n\r\n");
                return;
            }
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 200 OK\r\n");
            head.append("Content-Type: ").append(ctype).append("\r\n");
            head.append("Content-Length: ").append(data.length).append("\r\n");
            head.append("Cache-Control: public, max-age=300\r\n");
            head.append("ETag: ").append(etag).append("\r\n"); // v5 P3-11
            head.append("Connection: close\r\n\r\n");
            OutputStream os = socket.getOutputStream();
            os.write(head.toString().getBytes("UTF-8"));
            if (!headOnly) os.write(data);
            os.flush();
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

            // v4 P2-9: 只支持根目录（扁平下载目录，无子目录）。
            // 实测 /dav/foo/ 与 /dav/ 都返回 207 + 同一份 98KB 根列表，客户端会缓存错误结果。
            if (!"/".equals(path)) {
                send("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }

            if ("OPTIONS".equals(method)) {
                sendRaw(200, "OK", "text/plain",
                        "DAV: 1,2\r\nAllow: OPTIONS, PROPFIND, GET, HEAD\r\n", new byte[0]);
                return;
            }

            // PROPFIND：列出根目录（downloads）下的文件
            String depth = headers.get("depth");
            if (depth == null || depth.isEmpty()) depth = "1";
            // v4 P2-9: 不再静默把 infinity 降级为 1——明确 403，避免客户端误以为支持递归。
            if ("infinity".equalsIgnoreCase(depth.trim())) {
                send("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            int dep = "0".equals(depth) ? 0 : 1;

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
            // v15 P3-1 / v16 P3-2: 破缓存号用纯数字 BUILD_NO（无空格，curl 友好）；徽标仍用带前缀的 BUILD。
            return render("ui/layout.html", uiMap(
                    "TITLE", title,
                    "THEME_VARS", themeVarsCss(),
                    "THEME_JSON", themeVarsJson(),
                    "BUILD", BUILD_TAG,
                    "BUILD_NO", BUILD_NO,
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
                if (!isHexColor(v)) continue;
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
                    if (!isHexColor(v)) continue;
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
                    "MOBILE_URL", esc("http://" + localIp() + ":" + PORT + "/mobile.apk"),
                    "MOBILE_VER", esc(mobileVersionName()))); // v8 P3-7: 取实际下载包版本
            // v5 P2-5: 只读横幅放 #dyn 外（SSE 只更新 dyn，横幅不会被冲掉）。
            // 提示先导出备份，不显示"0 条=数据丢了"的误判。
            String roBanner = "";
            String idxPath = esc(store.indexFilePath() == null ? "" : store.indexFilePath().getAbsolutePath());
            if (store.isLoadFailed()) {
                // build 169（v38 P2-03）：加载失败 ≠ 空片库——明确提示并只提供原件下载（不导出空数组）
                String why = "too_large".equals(store.getFailKind()) ? "超过 16MB" : "损坏";
                roBanner = "<div class=\"bar2\" style=\"background:#fff3cd;color:#7a5b00;border:1px solid #ffcc80\">"
                        + "<strong>⚠ 索引文件" + why + "，未能载入</strong>（当前显示 0 条不是空片库）；"
                        + "原件已保留未覆盖：" + idxPath + "。请下载原件备份后再处理："
                        + "<a class=\"btn\" href=\"/api/exportraw\">⬇ 下载原索引文件</a></div>";
            } else if (!store.isWritable()) {
                // build 169（v38 P2-03）：save 超限/只读保护——不是损坏；内存数据仍可导出，也可下载原件
                roBanner = "<div class=\"bar2\" style=\"background:#fff3cd;color:#7a5b00;border:1px solid #ffcc80\">"
                        + "<strong>⚠ 记录索引已达 16MB 上限（或只读保护），本次修改未写入</strong>"
                        + "（原索引保留：" + idxPath + "，已载入 " + store.size() + " 条）；"
                        + "可下载原索引文件备份/排障："
                        + "<a class=\"btn\" href=\"/api/exportraw\">⬇ 下载原索引文件</a></div>";
            }
            return render("ui/index.html", uiMap(
                    "RO_BANNER", roBanner,
                    "LIST_BODY", listBodyHtml(),
                    "MOBILE_CARD", mobileCard,
                    "DL_DIR", esc(dlDir.getAbsolutePath())));
        }

        /** build 61: 主页行内下载进度；首屏直接输出当前值，随后由轻量 /api/jobs 更新。 */
        private String downloadProgressHtml(String id, JSONObject job, String siteId) {
            if (job == null) return "";
            int pct = job.optInt("progress", -1);
            long size = job.optLong("size", 0), total = job.optLong("total", 0);
            long speed = job.optLong("speed", 0);
            boolean known = pct >= 0 && total > 0;
            // v20 P3-7: 按 job.live 判「无限流」——只有真直播（无 ENDLIST）才标，VOD 的 m3u8 不再冒充无限流
            boolean infinite = job.optBoolean("live", false);
            String value = known ? pct + "%" : "正在下载";
            String detail = fmtSize(size) + (total > 0 ? " / " + fmtSize(total) : "")
                    + (speed > 0 ? " · " + fmtSize(speed) + "/s" : "")
                    + (infinite ? " · 无限流" : "");
            return "<div class=\"clip-download" + (known ? "" : " indeterminate") + "\" data-job=\""
                    + esc(id) + "\" role=\"progressbar\" aria-label=\"下载进度\""
                    + (known ? " aria-valuemin=\"0\" aria-valuemax=\"100\" aria-valuenow=\"" + pct + "\""
                            + " aria-valuetext=\"" + value + "\"" : "")
                    + "><div class=\"track\"><div class=\"fill\" style=\"width:"
                    + (known ? Math.max(0, Math.min(100, pct)) : 35) + "%\"></div></div>"
                    + "<span class=\"dl-detail\">" + esc(value + " · " + detail) + "</span>" + "<span class=\"dl-est\" style=\"display:block;font-size:12px;color:var(--muted);margin-top:2px\"></span></div>";
        }

        /** UI-2 build 56：主页卡片流 + 搜索 + 可分页开关；首屏与 SSE 推送共用，静态提示/二维码仍在 dyn 外。build 65 删 eyebrow/大标题，build 67 删 intro，build 68 删「全部投屏」标题行并把导出 JSON 移到工具行。 */
        private String listBodyHtml() { return listBodyHtml(dataFingerprint()); }

        /**
         * v26 P4-4: 列表 HTML 按数据指纹缓存。
         * SSE 每个客户端各自重渲染一次全量列表（561 条记录时每次约 1 秒级），
         * N 个客户端 = N 次渲染。缓存键与 SSE 判定「要不要重推」用的是同一个
         * dataFingerprint()（记录版本号 + 任务状态 + 目录 mtime + 重试态），
         * 所以命中缓存不会改变刷新时机，也不会显示过期内容。
         */
        private String listBodyHtml(String fpKey) {
            synchronized (listBodyLock) {
                if (listBodyCache != null && fpKey.equals(listBodyCacheKey)) return listBodyCache;
                String html = buildListBodyHtml();
                listBodyCache = html;
                listBodyCacheKey = fpKey;
                return html;
            }
        }

        /** 真正渲染列表主体（缓存未命中时调用） */
        private String buildListBodyHtml() {
            JSONArray arr = store.all();
            // build 148 (OPT-08): 一次目录扫描得到 文件名→字节数，不再每条记录 isFile()+length() 重复 stat。
            DlScan scan = scanDlDir();
            // build 157（v37 P1-07）：完整性未验证集合 = 磁盘旁路标记（重启后仍在）∪ 内存 job=partial。
            // 页面对 partial 的判断不再只看内存 job——否则重启后同一份未验证成品会显示成「已保存·可播放」。
            Set<String> partialNames = new HashSet<String>(scan.partialMarkers);
            partialNames.addAll(jobPartialFileNames());
            synchronized (partialForced) { partialNames.addAll(partialForced); } // build 169: 标记写失败的内存兜底也拦截
            // build 149 (N-1): 一次 StatFs 供下方 diskStatsJson 与统计欄（total/used/free）共用——
            // 原先 diskStatsJson() 与 totalBytes()/usedBytes()/freeBytes() 各自 statPair（合计 4 次）。
            long[] tf = statPair();
            StringBuilder cards = new StringBuilder();
            for (int i = arr.length() - 1; i >= 0; i--) {
                JSONObject r = arr.optJSONObject(i);
                if (r == null) continue;
                String id = String.valueOf(r.optInt("id"));
                String rawTitle = r.optString("title", "video");
                String title = esc(rawTitle);
                if (title.isEmpty()) title = "(无标题)";
                String site = esc(displaySiteId(r));
                String date = esc(r.optString("record_date", ""));
                String dur = r.optString("duration", "");
                JSONObject job = jobSnapshot(jobs.get(id)); // CR-06: 快照，避免渲染时并发写
                String st = job == null ? "" : job.optString("status", "");
                String savedName = recFileName(r); // M1: 实际文件名
                Long savedLenBox = scan.fileSizes.get(savedName);
                long savedLen = savedLenBox == null ? 0 : savedLenBox;
                boolean hasFile = savedLen > 0;
                String actions;
                String state;
                // P2-4B: 局域网投屏只记录不下载——播放/下载/收藏禁用，仅保留删除
                if (r.optBoolean("lan_only", false)) {
                    actions = "<span class=\"st\">局域网 DLNA 连接 · 只记录不下载</span> "
                            + "<a class=\"btn del\" href=\"/api/deletefull?id=" + id
                            + "&uuid=" + urlEncode(r.optString("uuid", ""))
                            + "\" onclick=\"return delFull(this)\">✕ 删除</a>";
                    state = "局域网 DLNA 连接 · 只记录不下载";
                } else if ("downloading".equals(st)) {
                    actions = downloadProgressHtml(id, job, r.optString("site_id"));
                    state = "下载中";
                } else if ("partial".equals(st) || (hasFile && partialNames.contains(savedName))) {
                    // v6 P2-7: 长度未知无法确认完整性——文件已发布但绝不显示「完成」。
                    // build 157（v37 P1-07）：重启后内存 job 没了，靠磁盘旁路标记仍然命中本分支；
                    // 与收藏页 / 手机端同一口径——不提供播放 / 下载，只留「重试补全」。
                    boolean liveJob = "partial".equals(st);
                    long size = liveJob ? job.optLong("size") : savedLen;
                    String pmsg = liveJob ? job.optString("msg", "") : "已下载，但无法确认完整性（长度未知），建议重试";
                    actions = "<a class=\"btn\" href=\"/api/download?id=" + id
                            + "&uuid=" + urlEncode(r.optString("uuid", ""))
                            + "\" onclick=\"return dlStart(this)\">↻ 重试补全</a> "
                            + "<span class=\"st\">" + esc(pmsg) + "</span>";
                    state = "部分下载 · 完整性未验证 · " + fmtSize(size);
                } else if (hasFile) {
                    // build 162（v37 P2-11）：「已保存」必须同时有文件在盘上——旧实现只看 status=done，
                    // 成品被 /api/delete 删掉后列表仍显示「已保存·可播放」（点开 404）；无文件时落到下方「未下载」可重下。
                    String fn = savedName;
                    long size = savedLen;
                    actions = "<a class=\"btn\" href=\"/play/" + urlEncode(fn) + "\">▶ 电脑播放</a> "
                            + "<a class=\"btn tv\" href=\"/api/playontv?name=" + urlEncode(fn)
                            + "\" onclick=\"return tvPlay(this)\">📺 电视播放</a> "
                            + "<a class=\"btn\" href=\"/file/" + urlEncode(fn) + "\">⬇ 下载</a> "
                            + "<a class=\"btn del\" href=\"/api/deletefull?id=" + id
                            + "&uuid=" + urlEncode(r.optString("uuid", ""))
                            + "\" onclick=\"return delFull(this)\">✕ 删除</a>";
                    state = "已保存 · " + fmtSize(size);
                } else if ("error".equals(st)) {
                    actions = "<a class=\"btn\" href=\"/api/download?id=" + id
                            + "&uuid=" + urlEncode(r.optString("uuid", ""))
                            + "\" onclick=\"return dlStart(this)\">重试</a>"
                            + "<span class=\"st\">" + esc(job.optString("msg", "")) + "</span>"
                            + " <a class=\"btn del\" href=\"/api/deletefull?id=" + id
                            + "&uuid=" + urlEncode(r.optString("uuid", ""))
                            + "\" onclick=\"return delFull(this)\">✕ 删除</a>"; // build 98: 失败记录也可删
                    state = "下载失败";
                } else {
                    actions = "<a class=\"btn\" href=\"/api/download?id=" + id
                            + "&uuid=" + urlEncode(r.optString("uuid", ""))
                            + "\" onclick=\"return dlStart(this)\">下载</a>"
                            + " <a class=\"btn del\" href=\"/api/deletefull?id=" + id
                            + "&uuid=" + urlEncode(r.optString("uuid", ""))
                            + "\" onclick=\"return delFull(this)\">✕ 删除</a>"; // build 98: 未下载记录也可删
                    state = "未下载";
                }
                if (!dur.isEmpty()) state += " · " + dur;
                // M1: 同名不同片被另存时明确标出，文件名旁可见，不靠通知
                if (r.optBoolean("conflict", false)) {
                    // v4 P3-2: 不在这里 esc——下方 clip-state 已经对 state 统一转义一次，
                    // 内层再 esc 会让文件名里的 & 变成 &amp; 二次转义。
                    state = "⚠️ 同名另存为 " + recFileName(r) + " · " + state;
                }
                boolean faved = r.optBoolean("favorite", false);
                String favBtn;
                if (r.optBoolean("lan_only", false)) {
                    favBtn = "<span class=\"btn fav\" style=\"opacity:.45;pointer-events:none\" "
                            + "title=\"局域网投屏不可收藏\">☆ 收藏</span>"; // P2-4B: 局域网记录禁用收藏
                } else {
                    favBtn = "<a class=\"btn fav" + (faved ? " on" : "") + "\" "
                            + "href=\"/api/favorite?id=" + id + "&on=" + (faved ? 0 : 1)
                            + "&uuid=" + urlEncode(r.optString("uuid", ""))
                            + "\" onclick=\"return favToggle(this)\" title=\"收藏的视频不会被自动清理\">"
                            + (faved ? "★ 已收藏" : "☆ 收藏") + "</a>";
                }
                // build 164（v37 P3-03）：检索串补「#编号」——卡片上显示的是「#123」，手机端
                // SearchFilter.haystack 也带 #编号，网页端原先只拼裸 id，搜「#123」不命中。
                String searchText = esc(rawTitle + " " + r.optString("site_id", "") + " "
                        + r.optString("record_date", "") + " " + id + " #" + id);
                // build 137: 卡片带 data-dl（是否有对应文件）与 data-id —— 前端据此做
                // 「已下载 / 未下载」筛选与勾选。只有**没有对应文件**的记录才给勾选框：
                // 批量删除只清理「没视频的列表项」，绝不牵扯任何已下载的视频。
                cards.append("<article class=\"clip\" data-search=\"").append(searchText)
                        .append("\" data-dl=\"").append(hasFile ? "1" : "0")
                        .append("\" data-id=\"").append(id).append("\">")
                        .append("<div class=\"clip-info\"><p class=\"clip-meta\">");
                if (!hasFile) {
                    // build 151 (UI-05): 勾选框补 aria-label（读屏可读出「勾选 #编号 标题」）；命中区靠 CSS .clip-pick 内边距放大
                    cards.append("<label class=\"clip-pick\" title=\"勾选后可批量删除这条历史记录（电视果上没有对应文件）\">"
                            + "<input type=\"checkbox\" class=\"rpick\" value=\"").append(id)
                            .append("\" aria-label=\"勾选 #").append(id).append(" ").append(title).append("\"></label> ");
                }
                cards.append(date).append(" · #").append(id);
                if (!site.isEmpty()) cards.append(" · ").append(site);
                cards.append("</p><h3>").append(title).append("</h3><p class=\"clip-state\">")
                        .append(esc(state)).append("</p></div><div class=\"clip-actions\">")
                        .append(actions).append(favBtn).append("</div></article>");
            }
            String clips = cards.length() > 0
                    ? "<section id=\"clipList\" class=\"clips\" aria-label=\"投屏记录\">" + cards + "</section>"
                    : "<section id=\"clipList\" class=\"clips\" aria-label=\"投屏记录\"></section>";
            clips += "<section id=\"clipEmpty\" class=\"empty" + (cards.length() > 0 ? " hidden" : "")
                    + "\"><h3>还没有投屏记录</h3><p>从手机向电视果投屏后，片库会自动更新，无需手动刷新。</p></section>";

            // build 79: 列表末尾「回到顶端」。放在 clips 之后（#dyn 内，SSE 重建时内联 onclick 仍有效）。
            // build 136: 末尾这一行同时放分页导航（到首页/上一页/下一页/到尾页），整行右对齐（CSS .list-end）。
            // 换页后要滚回分页条位置，否则用户点了「下一页」还停在页尾，看不到新的一页 —— libNav(...,true)。
            clips += "<div class=\"list-end\">"
                    + "<button type=\"button\" class=\"btn\" id=\"endFirst\" onclick=\"window.libNav('first',true)\">到首页</button>"
                    + "<button type=\"button\" class=\"btn\" id=\"endPrev\" onclick=\"window.libNav('prev',true)\">上一页</button>"
                    + "<button type=\"button\" class=\"btn\" id=\"endNext\" onclick=\"window.libNav('next',true)\">下一页</button>"
                    + "<button type=\"button\" class=\"btn\" id=\"endLast\" onclick=\"window.libNav('last',true)\">到尾页</button>"
                    + "<button type=\"button\" class=\"btn\" id=\"backToTop\""
                    + " onclick=\"window.scrollTo({top:0,behavior:'smooth'})\">⬆ 回到顶端</button></div>";

            // v17 P3-2: 磁盘统计复用 diskStatsJson()（与 /api/list 同一实现），不再单独遍历两遍。
            // build 149 (N-1): 复用上面那一次 statPair + scanDlDir，不再重复取。
            JSONObject ds = diskStatsJson(tf[0], tf[1], scan);
            long total = tf[0], free = tf[1], dl = ds.optLong("downloadBytes");
            long used = (total > 0 && free >= 0) ? (total - free) : -1;
            int dlCount = ds.optInt("fileCount"); // build 83: 统计栏「已下载 X条」，与 /api/files、管理页同口径
            int pct = (total > 0 && used >= 0) ? (int) (used * 100 / total) : 0;
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
            String metrics = "<section class=\"library-metrics\" aria-label=\"片库概览\">"
                    + "<div><small>投屏历史</small><strong>" + store.size() + " <em>条</em></strong></div>"
                    + "<div><small>已收藏</small><strong>" + store.favoriteCount() + " <em>条</em></strong></div>"
                    // build 83: 「已收藏」后新增「已下载 X条」（下载目录中的有效文件数）
                    + "<div title=\"下载目录中的视频文件数，与「管理 / 已下载文件」页一致\"><small>已下载</small><strong>"
                    + dlCount + " <em>条</em></strong></div>"
                    + "<div id=\"libFreeBox\" title=\"整机已用 " + pct + "% · 已下载 " + fmtSize(dl) + "（" + dlCount + " 个文件）\">"
                    + "<small>设备可用空间</small><strong id=\"libFree\">" + fmtSize(free) + "</strong>"
                    + "<div class=\"track\"><div class=\"fill\" id=\"libFreeFill\" style=\"width:" + pct + "%\"></div></div></div></section>";
            boolean resumeOn = store.isResumeOnBoot();
            // build 65 删 eyebrow/大标题，build 67 删副标题与「⭐ 查看收藏」，build 68 删「全部投屏」标题行；导出 JSON 移到工具行（导航里没有的入口）
            String tools = "<div class=\"library-tools\">"
                    + "<input id=\"clipSearch\" class=\"clip-search\" type=\"search\" placeholder=\"搜索标题、站点、日期或 #编号\" aria-label=\"搜索投屏记录\">"
                    // build 137: 按下载状态筛选 + 批量删除（只针对「没有对应文件」的记录）。
                    // 勾选框由服务端只在无文件的卡片上渲染，批量删因此永远碰不到已下载的视频。
                    + "<select id=\"clipFilter\" class=\"clip-filter\" title=\"按下载状态筛选历史条目\">"
                    + "<option value=\"all\">全部状态</option>"
                    + "<option value=\"dl\">已下载</option>"
                    + "<option value=\"nodl\">未下载</option></select>"
                    + "<span id=\"clipBulk\" class=\"clip-bulk\" hidden>"
                    + "<button type=\"button\" class=\"btn\" id=\"clipSelAll\">☐ 全选本页</button>"
                    + "<button type=\"button\" class=\"btn del\" id=\"clipDelSel\">✕ 删除选中</button></span>"
                    + "<label class=\"resume\" title=\"关闭后一次显示全部搜索结果\"><input type=\"checkbox\" id=\"pageToggle\" checked> 分页显示（每页 50 条）</label>"
                    // build 169（v38 P2-03）：索引未能载入时禁用导出（不提供导出空数组的入口）
                    + (store.isLoadFailed()
                        ? "<span class=\"btn\" style=\"opacity:.5;cursor:not-allowed\" title=\"索引文件未能载入，不能导出空数组；请用页面顶部「下载原索引文件」备份原件\">⬇ 导出 JSON（不可用）</span>"
                        : "<a class=\"btn\" href=\"/api/export\" title=\"导出全部投屏记录为 JSON 原始数据\">⬇ 导出 JSON</a>")
                    + "</div>";
            String bar = "<div class=\"bar\" style=\"margin-bottom:12px\">投屏即自动下载 · 数据变化自动更新，页面不刷新 · 直链有时效，太旧需重新投屏<br>"
                    + "<label title=\"关闭后：重启电视果只启动服务，不自动播放上次视频\" style=\"cursor:pointer;user-select:none\">"
                    + "<input type=\"checkbox\" id=\"resumeOnBoot\" onchange=\"setResume(this)\"" + (resumeOn ? " checked" : "")
                    + "> 重启后自动播放上次视频</label></div>"
                    + "<div id=\"clipPager\" class=\"pager\"><span class=\"page-info\" id=\"pageInfo\"></span>"
                    // build 136: 分页导航补「到首页 / 到尾页」——条目多时不必一页页点。
                    + "<button type=\"button\" class=\"btn\" id=\"pageFirst\">到首页</button>"
                    // build 150: 页首分页按钮去掉「← / →」箭头，与页尾「到首页 / 上一页 / 下一页 / 到尾页」文案一致。
                    + "<button type=\"button\" class=\"btn\" id=\"pagePrev\">上一页</button>"
                    + "<button type=\"button\" class=\"btn\" id=\"pageNext\">下一页</button>"
                    + "<button type=\"button\" class=\"btn\" id=\"pageLast\">到尾页</button>"
                    // build 79: 跳到页尾的「连接手机」二维码卡片。#mobileQrCard 在 #dyn 之外，
                    // 用按钮 + scrollIntoView 而不是 <a href="#...">——panel.js 会拦截同源链接做软导航。
                    + "<button type=\"button\" class=\"btn\" id=\"pageMobile\" onclick=\"window.scrollToMobile()\">📱 到页尾安装手机端</button></div>";
            // v14 P2-1: 不再自带 <div id="dyn"> 外壳——外壳由 index.html 提供，
            // SSE 载荷只推内层，避免同一 id 出现两次、搜索框被整棵重建丢焦点。
            return metrics + tools + bar + clips;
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
         * 每 2 秒轮询 /api/sysinfo（磁盘数字已并入，v16 P2-1），系统信息 5 秒；build 63 移除当前下载任务区域。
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

    /** build 150: 收藏列表排序用的一行（记录 + 落盘文件名/是否存在/体积）——排序前只 stat 一次，输出直接复用。 */
    private static final class FavRow {
        final JSONObject rec;
        final String fn;
        final boolean exists;
        final long size;
        FavRow(JSONObject rec, String fn, boolean exists, long size) {
            this.rec = rec; this.fn = fn; this.exists = exists; this.size = size;
        }
    }

    /** 收藏记录列表：sort=favdate(默认,收藏时间倒序)|date(投屏日期倒序)|name(文件名升序)|size(体积倒序) */
    private JSONArray favoritesJson(String sort) {
        JSONArray out = new JSONArray();
        JSONArray arr = store.all();
        List<FavRow> rows = new ArrayList<FavRow>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.optJSONObject(i);
            if (r == null || !r.optBoolean("favorite", false)) continue;
            String fn = recFileName(r);
            boolean exists = false;
            long size = 0;
            try {
                File f = new File(dlDir, fn);
                exists = f.isFile();
                if (exists) size = f.length();
            } catch (Exception ignored) {}
            rows.add(new FavRow(r, fn, exists, size));
        }
        // build 150: 收藏页排序与「管理 / 已下载文件」对齐（新增 date / size）——
        // 默认方向与管理页一致：date 倒序（新的在前）、name 升序、size 倒序；favdate 仍倒序。
        final String s = (sort == null || sort.isEmpty()) ? "favdate" : sort.toLowerCase(Locale.US);
        Collections.sort(rows, new Comparator<FavRow>() {
            public int compare(FavRow a, FavRow b) {
                // build 152 (F9): 收藏页卡片显示的是**标题**、不是落盘文件名——按文件名排会让
                // 「所见」与「所排」不一致（同名另存「标题 (2).mp4」、或标题被 safeFilename
                // 清洗/截断时尤其明显）。改为按 title 排；标题为空的老记录回退落盘文件名。
                if ("name".equals(s)) {
                    String ta = a.rec.optString("title", "");
                    String tb = b.rec.optString("title", "");
                    if (ta.isEmpty()) ta = a.fn;
                    if (tb.isEmpty()) tb = b.fn;
                    return ta.compareToIgnoreCase(tb);
                }
                if ("date".equals(s)) {
                    return b.rec.optString("record_date", "").compareTo(a.rec.optString("record_date", ""));
                }
                if ("size".equals(s)) return Long.compare(b.size, a.size);
                // 默认按收藏时间倒序（新的在前）
                return b.rec.optString("fav_date", "").compareTo(a.rec.optString("fav_date", ""));
            }
        });
        // P2-5: 完整性未验证集合只算一次，收藏卡片据此置灰播放/下载按钮
        Set<String> partialNames = partialFileNames();
        for (FavRow row : rows) {
            JSONObject r = row.rec;
            JSONObject o = new JSONObject();
            // build 50 (R1): 带 uuid —— 手机收藏页的删除也走 /api/deletefull，缺 uuid 会被 409 拒绝
            String[] keys = {"id", "uuid", "title", "record_date", "duration", "fav_date", "video_url"};
            for (String k : keys) {
                try { o.put(k, r.opt(k)); } catch (Exception ignored) {}
            }
            try { o.put("site_id", displaySiteId(r)); } catch (Exception ignored) {} // 显示层修正 bilibili
            try {
                o.put("file", row.fn);
                o.put("conflict", r.optBoolean("conflict", false)); // M1: 同名另存标记
                // build 148 (OPT-08): 同一条记录原先对 f.isFile() 调 3 次，这里只算一次复用
                o.put("downloaded", row.exists);
                o.put("size", row.exists ? row.size : 0);
                // P2-5: 完整性未验证（partial）与 /api/files 同口径透出，供收藏页置灰按钮
                o.put("partial", row.exists && partialNames.contains(row.fn));
                // build 152 (F4): 透出该记录当前的下载任务状态（"" = 无任务）——收藏页把它纳入
                // 列表签名，后台下载失败（status=error）时签名才会变化并触发重绘，
                // 下载按钮才可能从「✓ 已开始下载」恢复成可点。
                o.put("job_status", jobStatus(jobs.get(String.valueOf(r.opt("id")))));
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
    /** 显示层站点修正：入库时未识别 bilibili 域名而落 "other" 的记录，按直链显示为 bilibili（不改数据，重新投屏时 fillMissing 固化） */
    private static String displaySiteId(JSONObject r) {
        String s = r.optString("site_id", "");
        if (!"other".equals(s) && !s.isEmpty()) return s;
        String lu = r.optString("video_url", "").toLowerCase();
        if (lu.contains("bilibili") || lu.contains("bilivideo") || lu.contains("biliapi")) return "bilibili";
        return s;
    }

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

    /** v7 P2-3: 完整性未验证（status=partial）的文件名集合，供 /api/files 透出给手机端。
     *
     *  build 157（v37 P1-07）：从「只读内存 job」改为「内存 job ∪ 磁盘旁路标记 &lt;file&gt;.partial」——
     *  重启后内存清空但标记还在，同一份未通过校验的成品仍然按 partial 对待（不再自动升级为完整）。
     *  仍只读：不改发布行为、不写 Store 字段。 */
    private Set<String> partialFileNames() {
        Set<String> names = jobPartialFileNames();
        synchronized (partialForced) { names.addAll(partialForced); } // build 169: 标记写失败的内存兜底
        try {
            File[] fs = dlDir.listFiles();
            if (fs != null) for (File f : fs) {
                String n = f.getName();
                if (!PartialMark.isMarker(n)) continue; // build 169: isMarker 已同时认 .partial / .partial2（含目录占位）
                String base = PartialMark.fileNameOf(n);
                if (!base.isEmpty() && new File(dlDir, base).isFile()) names.add(base); // 成品还在才算数
            }
        } catch (Exception ignored) {}
        return names;
    }

    /** build 157: 仅「内存 job status=partial」的文件名集合（O(jobs)）。
     *  页面渲染已经用 scanDlDir() 扫过一遍目录时，用 DlScan.partialMarkers ∪ 本方法，避免重复 listFiles。 */
    private Set<String> jobPartialFileNames() {
        Set<String> names = new HashSet<String>();
        for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
            JSONObject snap = jobSnapshot(e.getValue());
            if (snap != null && "partial".equals(snap.optString("status", ""))) {
                String f = snap.optString("file", "");
                if (!f.isEmpty()) names.add(new File(f).getName());
            }
        }
        return names;
    }

    /** build 157（v37 P1-07）：给成品写「完整性未验证」旁路标记（&lt;file&gt;.partial），重启后仍生效。
     *  build 169（v38 P1-07）：主标记创建/触碰失败（含被同名目录占用）时尝试 &lt;file&gt;.partial2；
     *  仍失败则加入 partialForced 内存兜底并返回 false（当前进程所有入口都按 partial 拦截）。 */
    private boolean markPartial(String fname) {
        if (fname == null || fname.isEmpty()) return false;
        String base = new File(fname).getName();
        File m = new File(dlDir, PartialMark.markerName(base));
        try {
            if (m.exists()) {
                // 文件或同名目录占位都算标记已存在（目录占位保守拦截，重启后仍有效）
                if (m.isFile()) m.setLastModified(System.currentTimeMillis());
                partialForced.add(base);
                Log.w("CastList", "partial marker set (exists): " + m.getName());
                return true;
            }
            if (m.createNewFile()) {
                partialForced.add(base);
                Log.w("CastList", "partial marker set: " + m.getName());
                return true;
            }
            Log.w("CastList", "partial marker create failed: " + m.getName());
        } catch (Exception e) {
            Log.w("CastList", "partial marker set: " + e.getMessage());
        }
        // 主标记不可用 → 尝试兜底第二旁路标记
        File m2 = new File(dlDir, PartialMark.markerName2(base));
        try {
            if (m2.exists()) {
                if (m2.isFile()) m2.setLastModified(System.currentTimeMillis());
                partialForced.add(base);
                Log.w("CastList", "partial marker2 set (exists): " + m2.getName());
                return true;
            }
            if (m2.createNewFile()) {
                partialForced.add(base);
                Log.w("CastList", "partial marker2 set: " + m2.getName());
                return true;
            }
            Log.w("CastList", "partial marker2 create failed: " + m2.getName());
        } catch (Exception e) {
            Log.w("CastList", "partial marker2 set: " + e.getMessage());
        }
        partialForced.add(base);
        Log.w("CastList", "partial marker create failed, forced in-memory: " + base);
        return false;
    }

    /** build 157（v37 P1-07）：仅当成品通过校验（done）或成品已被删除时清标记。
     *  build 169（v38 P1-07）：主/备两种标记都清；删除失败（如目录非空）保留拦截并告警，
     *  仅当两种标记路径都已不存在时才移除内存兜底。
     *  下载失败 / 中止 / 再次 partial 绝不能走到这里——那就等于「自动升级为完整」。 */
    private void clearPartial(String fname) {
        if (fname == null || fname.isEmpty()) return;
        String base = new File(fname).getName();
        File m1 = new File(dlDir, PartialMark.markerName(base));
        File m2 = new File(dlDir, PartialMark.markerName2(base));
        try {
            if (m1.exists() && !m1.delete()) Log.w("CastList", "partial marker delete failed: " + m1.getName());
        } catch (Exception ignored) {}
        try {
            if (m2.exists() && !m2.delete()) Log.w("CastList", "partial marker delete failed: " + m2.getName());
        } catch (Exception ignored) {}
        if (!m1.exists() && !m2.exists()) partialForced.remove(base);
    }

    /** build 160（v37 P1-01）：把当前已知实体标识 + 总长写进断点旁路 meta。
     *  build 167（v38 P1-01）：同时写 k（etag/lm/""）；len 只写已核实总长——206 数字总长（crTotal）
     *  优先，其次 200 全量的 Content-Length（getLen）；206 总长 `*`（crTotalUnknown）一律写 0；
     *  尚未发请求前沿用已绑定的 metaLen。 */
    private void writeResumeMeta(File partial, JSONObject j) {
        if (partial == null) return;
        String v = (j != null) ? j.optString("validator", "") : "";
        String k = (j != null) ? j.optString("validatorKind", "") : "";
        long len = 0;
        if (j != null && !j.optBoolean("crTotalUnknown", false)) {
            long cr = j.optLong("crTotal", -1);
            long gl = j.optLong("getLen", -1);
            long ml = j.optLong("metaLen", -1);
            len = cr > 0 ? cr : (gl > 0 ? gl : (ml > 0 ? ml : 0));
        }
        ResumeMeta.write(partial, v, len, k);
    }

    /** build 160（v37 P1-01）：删除某文件的断点旁路 meta（文件本身可能已不存在/已发布）。 */
    private void clearRmetaOf(File base) {
        if (base == null) return;
        try {
            File m = ResumeMeta.metaFile(base);
            if (m.exists() && !m.delete()) Log.w("CastList", "rmeta delete failed: " + m.getName());
        } catch (Exception ignored) {}
    }

    /**
     * build 160（v37 P1-01）：「已下满」捷径的实体核对（评审 R03：旧实现只经 HEAD 就发布，无 GET）。
     * 拉取前 64KB 与本地文件逐字节比对，同时核对 Content-Range 起点/总长；带 If-Range。
     * build 161（v37 F-6①）：① 样本从 16B 扩到 64KB；② 只接受 206。
     * build 167（v38 P1-01）：前缀比对仅作附加检查——必须同时具备可信实体依据
     *   （job.validator/validatorKind 来自 .rmeta 或本轮可信响应）且本次 206 回显同一校验器
     *   （EntityTrust.responseMatches）+ 数字总长等于 remoteLen 才放行；V02 旧版前缀相同也拒。
     */
    private boolean verifyEntityPrefix(String url, File out, long remoteLen, JSONObject job) {
        final int SAMPLE = 64 * 1024; // build 161（F-6①）：核对样本 64KB
        HttpURLConnection c = null;
        try {
            String v = (job != null) ? job.optString("validator", "") : "";
            String vk = (job != null) ? job.optString("validatorKind", "") : "";
            if (EntityTrust.kindOf(v, vk).isEmpty()) {
                Log.w("CastList", "already-complete check: no trusted entity validator — cannot confirm");
                return false;
            }
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            c.setRequestProperty("Range", "bytes=0-" + (SAMPLE - 1));
            if (!v.isEmpty()) c.setRequestProperty("If-Range", v);
            int code = c.getResponseCode();
            if (code >= 400) {
                Log.w("CastList", "already-complete check: HTTP " + code);
                return false;
            }
            // build 161（F-6①）：非 206（典型是 200 整包）无法确认是同一实体 → 不通过
            if (code != 206) {
                Log.w("CastList", "already-complete check: HTTP " + code + " (非 206，无法核对实体)");
                return false;
            }
            // build 167（v38 P1-01）：206 必须回显与可信依据一致的校验器（强 ETag 或 LM 相等）
            if (!EntityTrust.responseMatches(v, vk,
                    c.getHeaderField("ETag"), c.getHeaderField("Last-Modified"))) {
                Log.w("CastList", "already-complete check: response validator missing/mismatch");
                return false;
            }
            long[] crParts = parseContentRange(c.getHeaderField("Content-Range"));
            if (crParts == null) {
                Log.w("CastList", "already-complete check: Content-Range missing/unparsable");
                return false;
            }
            if (crParts[0] != 0) {
                Log.w("CastList", "already-complete check: Content-Range start " + crParts[0] + " != 0");
                return false;
            }
            // build 167：必须是数字总长且与 remoteLen 相等（`*` 总长无法确认实体已下满）
            if (crParts[2] <= 0 || crParts[2] != remoteLen) {
                Log.w("CastList", "already-complete check: entity total " + crParts[2] + " != " + remoteLen);
                return false;
            }
            int want = (int) Math.min((long) SAMPLE, out.length());
            if (want <= 0) return false;
            byte[] remote = new byte[want];
            InputStream is = c.getInputStream();
            int rn = 0;
            try {
                while (rn < want) {
                    int k = is.read(remote, rn, want - rn);
                    if (k <= 0) break;
                    rn += k;
                }
            } finally {
                try { is.close(); } catch (Exception ignored) {}
            }
            if (rn < want) return false; // 远端前缀比本地短 → 实体不同或异常
            byte[] local = new byte[want];
            FileInputStream fis = new FileInputStream(out);
            int ln = 0;
            try {
                while (ln < want) {
                    int k = fis.read(local, ln, want - ln);
                    if (k <= 0) break;
                    ln += k;
                }
            } finally {
                try { fis.close(); } catch (Exception ignored) {}
            }
            if (ln != want) return false;
            for (int i = 0; i < want; i++) {
                if (remote[i] != local[i]) {
                    Log.w("CastList", "already-complete check: prefix mismatch @" + i + " (sample " + want + "B)");
                    return false;
                }
            }
            // build 167：前缀一致仅作附加检查——汇总判定走 ResumePolicy（上面每项均已单独校验）
            return ResumePolicy.shortcutAllowed(true, true, true, crParts[0], crParts[2], true, remoteLen);
        } catch (Exception e) {
            Log.w("CastList", "already-complete entity check failed: " + e.getMessage());
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** build 157: 成品此刻是否处于「完整性未验证」——磁盘旁路标记命中，或内存 job 正标 partial。
     *  build 169（v38 P1-07）：统一口径 = 主/备标记路径 exists()（文件或目录均算）
     *  ∪ partialForced 内存兜底 ∪ 内存 job status=partial。 */
    private boolean isPartialNow(String fname) {
        if (fname == null || fname.isEmpty()) return false;
        String base = new File(fname).getName();
        if (partialForced.contains(base)) return true;
        try {
            if (new File(dlDir, PartialMark.markerName(base)).exists()) return true;
            if (new File(dlDir, PartialMark.markerName2(base)).exists()) return true;
        } catch (Exception ignored) {}
        for (Map.Entry<String, JSONObject> e : jobs.entrySet()) {
            JSONObject snap = jobSnapshot(e.getValue());
            if (snap != null && "partial".equals(snap.optString("status", ""))) {
                String f = snap.optString("file", "");
                if (!f.isEmpty() && base.equals(new File(f).getName())) return true;
            }
        }
        return false;
    }

    /** build 157（v37 P1-07）：启动回收孤儿旁路标记——对应成品已不在（手工删除等）时清掉；
     *  成品仍在的标记一律保留（标记本身就是「未验证」）。
     *  build 169（v38 P1-07）：同时覆盖主/备两种标记（不要求 isFile，目录占位同样处理）。 */
    private void cleanupOrphanPartialMarkers() {
        try {
            File[] fs = dlDir.listFiles();
            if (fs == null) return;
            int removed = 0;
            for (File f : fs) {
                String n = f.getName();
                if (!PartialMark.isMarker(n)) continue;
                String base = PartialMark.fileNameOf(n);
                if (!base.isEmpty() && new File(dlDir, base).isFile()) continue;
                if (f.delete()) removed++;
                else if (f.exists()) Log.w("CastList", "orphan partial marker delete failed: " + n);
            }
            if (removed > 0) Log.i("CastList", "orphan partial markers removed: " + removed);
        } catch (Exception e) {
            Log.w("CastList", "cleanupOrphanPartialMarkers: " + e.getMessage());
        }
    }

    /** build 122: /api/files 并发请求合并状态（详见 coalescedFilesScan）。非缓存：结果只在
     *  「扫描进行期间到达的请求」间共享，新突发一律全新扫描，无失效问题，不碰统计缓存禁区。 */
    private final Object filesScanLock = new Object();
    private boolean filesScanActive = false;
    private int filesScanWaiting = 0;
    private List<DlStat> filesScanResult = null;

    /** build 122: 一次目录扫描的产物；name/size/mtime 在 worker 线程一次性 stat 取齐，
     *  共享者拿副本后各自排序，不再重复打磁盘。 */
    private static final class DlStat {
        final String name;
        final long size;
        final long mtime;
        DlStat(String n, long s, long m) { name = n; size = s; mtime = m; }
    }

    /**
     * build 122: /api/files 的目录扫描并发合并。
     * SSE 刷新风暴下同时到达的多个请求共享同一次扫描（含逐文件 stat），
     * 把「N 个请求各扫一遍」变成「一次扫描 + N-1 个等待者」。数据永远新鲜：
     * 只有在扫描进行中到达的请求才能拿到本次结果；扫描结束后的新请求必然触发全新扫描。
     * 磁盘饱和时旧实测 /api/files 单次 14s，N 并发各扫一遍会互相拖慢磁盘；合并后只扫一遍。
     */
    private List<DlStat> coalescedFilesScan() {
        while (true) {
            synchronized (filesScanLock) {
                if (filesScanActive) {
                    filesScanWaiting++;
                    while (filesScanActive) {
                        try { filesScanLock.wait(1000); }
                        catch (InterruptedException e) { break; }
                    }
                    if (filesScanResult != null) return new ArrayList<DlStat>(filesScanResult);
                    filesScanWaiting--; // worker 失败：重新走状态机（可能自己当 worker）
                    continue;
                }
                filesScanActive = true;
                filesScanResult = null;
                filesScanWaiting = 0;
            }
            List<DlStat> res = new ArrayList<DlStat>();
            try {
                File[] fs = dlDir.listFiles();
                if (fs != null) for (File f : fs) {
                    if (!f.isFile()) continue;
                    if (isTransientFile(f.getName())) continue;
                    res.add(new DlStat(f.getName(), f.length(), f.lastModified()));
                }
            } catch (Throwable ignored) {}
            synchronized (filesScanLock) {
                filesScanActive = false;
                filesScanResult = res;
                if (filesScanWaiting > 0)
                    Log.i("CastList", "files scan coalesced: shared with " + filesScanWaiting + " request(s)");
                filesScanLock.notifyAll();
            }
            return res;
        }
    }

    /** 已下载文件清单：sort=name(默认)|size|date，供管理页排序 */
    private JSONArray filesJson(String sort) {
        JSONArray out = new JSONArray();
        List<DlStat> list = coalescedFilesScan(); // build 122: 并发合并，同一突发共享一次扫描
        Set<String> partialNames = partialFileNames(); // v7 P2-3: 只算一次
        final String s = (sort == null || sort.isEmpty()) ? "name" : sort.toLowerCase(Locale.US);
        Collections.sort(list, new Comparator<DlStat>() {
            public int compare(DlStat a, DlStat b) {
                if ("size".equals(s)) return Long.compare(a.size, b.size);
                if ("date".equals(s)) return Long.compare(b.mtime, a.mtime);
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        Set<String> favNames = favoriteFileNames(); // v21: 只算一次，避免 N×M 嵌套
        // build 83: 文件名 → 投屏记录 #编号。管理页据此显示与播放列表相同的编号，
        // 替代原来的「当前排序行号补零」(('0'+(i+1)).slice(-2) 超过 99 会回绕成 00/01)。
        Map<String, Integer> nameToId = new HashMap<String, Integer>();
        JSONArray allRecords = store.all();
        for (int i = 0; i < allRecords.length(); i++) {
            JSONObject r = allRecords.optJSONObject(i);
            if (r == null) continue;
            String fn = recFileName(r);
            if (!nameToId.containsKey(fn)) nameToId.put(fn, r.optInt("id"));
        }
        for (DlStat d : list) {
            JSONObject o = new JSONObject();
            try {
                o.put("name", d.name);
                o.put("size", d.size);
                o.put("date", d.mtime);
                o.put("favorite", favNames.contains(d.name));
                // build 83: 有对应投屏记录才带 id；文件仍在但历史记录已删除时不带
                Integer rid = nameToId.get(d.name);
                if (rid != null) o.put("id", rid.intValue());
                // v7 P2-3: 完整性未验证（远端长度未知、标 partial）的文件透出给手机端，
                // 手机列表据此把「播放 / 下载到手机」置灰；普通文件不带该字段（默认 false）。
                if (partialNames.contains(d.name)) o.put("partial", true);
            } catch (Exception ignored) {}
            out.put(o);
        }
        return out;
    }

    // ===== 工具方法 =====
    // v34: 删除 ALIAS_HOST 常量（tvguo.com 别名不可访问，页面统一用 localIp() 真实地址）

    /**
     * build 147 (OPT-03): 一次 StatFs 同时取 total/free，避免同一请求里反复 new StatFs。
     * 返回 {total, free}；取不到时都为 -1（语义同旧的 totalBytes()/freeBytes()）。
     */
    private long[] statPair() {
        try {
            StatFs sf = new StatFs(dlDir.getPath());
            return new long[]{ sf.getTotalBytes(), sf.getAvailableBytes() };
        } catch (Exception e) { return new long[]{ -1, -1 }; }
    }

    private long freeBytes() {
        return statPair()[1];
    }

    /** 存储总容量（整个 /data 分区，下载与系统数据共用） */
    private long totalBytes() {
        return statPair()[0];
    }

    /** 已用容量 = 总容量 - 可用 */
    private long usedBytes() {
        long[] tf = statPair();
        return (tf[0] > 0 && tf[1] >= 0) ? (tf[0] - tf[1]) : -1;
    }

    /** v17 P3-2: 下载目录统计统一由 diskStatsJson() 实现（一次遍历同时算占用与文件数），
     *  /api/list 与首页统计栏均复用它——旧的 downloadBytes()/fileCount() 已删除，
     *  避免同一份规则写两遍将来改一处漏一处。 */

    /** v16 P2-1: 磁盘统计一次遍历同时算总量/已用/可用/下载占用/文件数——
     *  供 /api/sysinfo 返回（状态页每 2 秒轮询它），不再让状态页拉全量 /api/list。 */
    private JSONObject diskStatsJson() {
        long[] tf = statPair();
        return diskStatsJson(tf[0], tf[1]);
    }

    /**
     * build 148 (OPT-03/OPT-08): 一次目录扫描的结果——磁盘统计与「文件是否存在/大小」共用同一份快照。
     * fileSizes = 所有普通文件（不滤 transient）→ 对应 /api/list 的 downloaded 与首页卡片 hasFile 原口径；
     * downloadBytes/fileCount 仍按 !isTransientFile() 口径（与旧 diskStatsJson 一致）。
     */
    private static final class DlScan {
        final Map<String, Long> fileSizes = new HashMap<String, Long>();
        /** build 157 (v37 P1-07): 磁盘上有 &lt;file&gt;.partial 且成品仍在的文件名（完整性未验证）。 */
        final Set<String> partialMarkers = new HashSet<String>();
        long downloadBytes;
        int fileCount;
    }

    /** build 148 (OPT-03/OPT-08): 一次 listFiles() 扫完都算出。 */
    private DlScan scanDlDir() {
        DlScan s = new DlScan();
        try {
            File[] fs = dlDir.listFiles();
            if (fs != null) for (File f : fs) {
                String n = f.getName();
                if (f.isFile()) {
                    long len = f.length();
                    s.fileSizes.put(n, len);
                    if (!isTransientFile(n)) { s.downloadBytes += len; s.fileCount++; }
                }
                // build 169（v38 P1-07）：标记识别不再整体跳过目录——目录占位同样算标记；
                // 仍以 retainAll(fileSizes) 限定成品仍在盘上，孤儿标记不算。
                if (PartialMark.isMarker(n) || PartialMark.isMarker2(n)) s.partialMarkers.add(PartialMark.fileNameOf(n));
            }
            s.partialMarkers.retainAll(s.fileSizes.keySet()); // 成品不在的孤儿标记不算
        } catch (Exception e) {
            Log.w("CastList", "scanDlDir: " + e.getMessage());
        }
        return s;
    }

    /** build 147 (OPT-03): 传入已取到的 total/free，避免重复构造 StatFs（/api/list 复用）。 */
    private JSONObject diskStatsJson(long total, long free) {
        return diskStatsJson(total, free, scanDlDir());
    }

    /** build 148 (OPT-03/OPT-08): 传入已取到的 total/free 与同一次目录扫描结果。 */
    private JSONObject diskStatsJson(long total, long free, DlScan scan) {
        JSONObject js = new JSONObject();
        try {
            js.put("totalBytes", total);
            js.put("freeBytes", free);
            js.put("usedBytes", (total > 0 && free >= 0) ? (total - free) : -1);
            js.put("downloadBytes", scan.downloadBytes);
            js.put("fileCount", scan.fileCount);
        } catch (Exception e) {
            Log.w("CastList", "diskStats: " + e.getMessage());
        }
        return js;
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

    /** CPU 型号：优先 Hardware（Amlogic），再试 model name。复审 P3-8(v3): 型号运行时不变，缓存结果。 */
    private static volatile String cachedCpuModel = null;
    private static String readCpuModel() {
        if (cachedCpuModel != null) return cachedCpuModel;
        BufferedReader br = null;
        String result = "未知";
        try {
            br = new BufferedReader(new FileReader("/proc/cpuinfo"));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("Hardware") || line.startsWith("model name")) {
                    int p = line.indexOf(':');
                    if (p > 0) { result = line.substring(p + 1).trim(); break; }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (br != null) try { br.close(); } catch (Exception ignored) {}
        }
        cachedCpuModel = result;
        return result;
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

    /** build 148 (OPT-09): 系统负载（/proc/loadavg 前三个值 1/5/15 分钟）一次读完拆出；
     *  build 149 (N-2): split 复用预编译的 WHITESPACE_PATTERN（原先每次 String.split 重编正则）。 */
    private static double[] readLoads() {
        double[] out = new double[]{-1, -1, -1};
        String s = readFirstLine("/proc/loadavg");
        if (s == null) return out;
        String[] p = WHITESPACE_PATTERN.split(s.trim());
        for (int i = 0; i < 3 && i < p.length; i++) {
            try { out[i] = Double.parseDouble(p[i]); } catch (Exception ignored) {}
        }
        return out;
    }

    /** build 148 (OPT-09): SystemProperties.get 反射结果缓存（运行时不变）；null=不可用哨兵。 */
    private static volatile boolean ADB_PORT_LOOKED_UP = false;
    private static volatile java.lang.reflect.Method ADB_PORT_METHOD = null;

    private static java.lang.reflect.Method adbPortMethod() {
        if (!ADB_PORT_LOOKED_UP) {
            synchronized (WebServer.class) {
                if (!ADB_PORT_LOOKED_UP) {
                    try {
                        Class<?> sp = Class.forName("android.os.SystemProperties");
                        ADB_PORT_METHOD = sp.getMethod("get", String.class);
                    } catch (Throwable ignored) { ADB_PORT_METHOD = null; }
                    ADB_PORT_LOOKED_UP = true;
                }
            }
        }
        return ADB_PORT_METHOD;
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
            double[] loads = readLoads();
            js.put("load1", loads[0]);
            js.put("load5", loads[1]);
            js.put("load15", loads[2]);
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
            // v16 P2-1: 磁盘统计并入 sysinfo——状态页每 2 秒轮询本接口即可拿到磁盘数字，
            // 不必再拉全量 /api/list（整库序列化 + N 次 stat + 147KB 响应）。
            try { js.put("diskStats", diskStatsJson()); } catch (Exception ignored) {}
            // v29: USB 调试（ADB）状态，供状态页判断能否从电脑安装 APK
            js.put("adb_enabled", Settings.Global.getInt(
                    ctx.getContentResolver(), Settings.Global.ADB_ENABLED, 0));
            try {
                java.lang.reflect.Method m = adbPortMethod();
                js.put("adb_port", m == null ? "" : String.valueOf(m.invoke(null, "service.adb.tcp.port")));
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
        return pickLocalIp();
    }

    /** 新-P3-1: 选本机局域网 IPv4——优先物理接口 + 私网，跳过 VPN/虚拟网卡；两处共用 */
    static String pickLocalIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                String name = ni.getName();
                if (name == null) continue;
                String ln = name.toLowerCase(Locale.US);
                // 跳过 VPN / 虚拟网卡
                if (ln.startsWith("tun") || ln.startsWith("ppp") || ln.startsWith("dummy")
                        || ln.startsWith("rmnet") || ln.startsWith("vbox") || ln.startsWith("ipsec")) continue;
                if (!ni.isUp()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a.isLoopbackAddress() || !(a instanceof java.net.Inet4Address)
                            || a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    if (isPrivateV4(ip)) return ip; // 物理私网接口优先
                    if (fallback == null) fallback = ip;
                }
            }
            return fallback != null ? fallback : "192.168.1.1";
        } catch (Exception e) { return "192.168.1.1"; }
    }

    /** 172.16.0.0/12 等私网 IPv4 判定（与手机端 TvGuoDiscovery 口径一致） */
    static boolean isPrivateV4(String ip) {
        if (ip == null) return false;
        String[] p = ip.split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]);
            return (a == 10) || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168);
        } catch (Exception e) { return false; }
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
