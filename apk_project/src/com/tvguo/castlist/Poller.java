package com.tvguo.castlist;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.*;

/**
 * DLNA 轮询线程：每 10 秒查一次本机 UPnP AVTransport 服务。
 * - GetMediaInfo  → CurrentURI（视频直链）
 * - GetPositionInfo → 标题 / 时长 / 封面（元数据是 &lt; 转义的，需反转义）
 * 抓到新 URI 就交给 Store 去重入库。这是 DLNA 订阅在 TV 端落地的简化替代方案。
 *
 * build 118: 控制地址不再硬编码 127.0.0.1:39620 —— 2026-12-25 实测设备 DLNA 已漂到 39630，
 * 硬编码导致每 10 秒静默连死端口（soap 内部吞异常），投屏不再入库也不再下载。
 * 改由 {@link DlnaLocator} 发现（被动 NOTIFY 为主 + M-SEARCH + 端口探测兜底）。
 */
public class Poller implements Runnable, DlnaLocator.EventListener {
    private static final String SOAP_ACTION_PREFIX =
            "\"urn:schemas-upnp-org:service:AVTransport:1#%s\"";
    /** build 119: 事件驱动后，轮询只作兜底（订阅失效 / 丢事件时） */
    private static final long POLL_FALLBACK_MS = 60000L;
    /** build 119: 两次 pollOnce 的最小间隔，防止事件连发造成 SOAP 风暴 */
    private static final long MIN_POLL_GAP_MS = 1000L;

    private final Context ctx;
    private final Store store;
    private final WebServer webServer; // v4: 抓到新片时触发自动下载
    private final DlnaLocator locator; // build 118: DLNA 地址发现
    private final SimpleDateFormat dateFmt =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
    // build 57: 同一个播放会话不要每 10 秒 touch 一次，避免无意义的磁盘写入与 SSE 全量刷新。
    private String lastUri = "";
    private int lastPosSec = -1;
    private long lastFallbackTouch = 0;
    // build 118: DLNA 不可达时按 1 分钟节流告警，避免每 10 秒刷屏（旧实现完全静默，查不到原因）
    private long lastUnreachableLog = 0;
    // build 154 (N-1): 「设备在线但服务返回错误状态」单独节流（与不可达分开记，避免互相吞掉告警）
    private long lastServiceErrLog = 0;
    // build 119: 事件驱动状态
    private final Object pollLock = new Object();
    private volatile boolean eventPending = false;
    private volatile long lastPollMs = 0;
    private volatile int eventCount = 0;
    private volatile int pollCount = 0;
    // 复审 P2-1(v3): 同一会话里元数据（标题/时长）可能首轮拿不到。记录本会话已尝试补全次数，
    // 允许有限次（2 次）补全，避免"永久 return 导致记录停在 (无标题)"。换 URI 时重置。
    private int fillAttempts = 0;
    // v20 P3-1: tombstone 跳过日志按 1 分钟节流，不再每 10 秒打一次
    private long lastTombstoneLog = 0;
    // v10 细节观察: 服务销毁标志——soap 返回后、入库前检查，避免销毁后仍入库/触发下载
    private volatile boolean stopping = false;

    /** v20 P3-1: URI 短哈希（日志去敏且可检索），不再把完整直链打进 logcat，也不再打恒为 0 的 #id */
    private static String uriHash(String uri) {
        if (uri == null) return "null";
        int h = 7;
        for (int i = 0; i < uri.length(); i++) h = h * 31 + uri.charAt(i);
        return Integer.toHexString(h);
    }

    /** MainService.onDestroy 调用：标记停止，后续 pollOnce 不再入库 */
    public void stop() {
        stopping = true;
        // build 119: 唤醒可能正阻塞在 pollLock.wait 的轮询线程，让它立刻退出
        synchronized (pollLock) { pollLock.notifyAll(); }
    }

    public Poller(Context ctx, WebServer webServer) {
        this.ctx = ctx;
        this.store = Store.getInstance(ctx);
        this.webServer = webServer;
        this.locator = DlnaLocator.get(ctx); // build 118
    }

    @Override
    public void run() {
        Log.i("CastList", "Poller started");
        // build 119: 注册事件监听——收到 DLNA NOTIFY 立即唤醒轮询，不再干等 10 秒
        locator.setEventListener(this);
        // 首次延迟 3 秒，等服务与网络完全起来
        try { Thread.sleep(3000); } catch (InterruptedException e) { return; }

        while (!Thread.currentThread().isInterrupted()) {
            try {
                // 事件可能连发（SetAVTransportURI + Play 各一条），最小间隔保护避免风暴
                long gap = System.currentTimeMillis() - lastPollMs;
                if (lastPollMs > 0 && gap < MIN_POLL_GAP_MS) {
                    Thread.sleep(MIN_POLL_GAP_MS - gap);
                }
                eventPending = false;
                pollOnce();
                lastPollMs = System.currentTimeMillis();
                pollCount++;
                if (eventCount > 0 && pollCount <= 3) {
                    // build 119: 前几次确认「事件 → 立即轮询」链路真的生效
                    Log.i("CastList", "poll #" + pollCount + " done (events=" + eventCount + ")");
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                Log.w("CastList", "poll error: " + e.getMessage());
            }
            // build 119: 等事件唤醒；没有事件时最多等兜底间隔（60s）再轮询一次。
            // 旧实现固定 10s 轮询；现在事件是主路径，轮询只作订阅失效/丢事件时的兜底。
            synchronized (pollLock) {
                if (!eventPending && !stopping) {
                    try { pollLock.wait(POLL_FALLBACK_MS); }
                    catch (InterruptedException e) { break; }
                }
            }
        }
        Log.i("CastList", "Poller stopped");
    }

    /** build 119: DLNA 事件回调（由 DlnaLocator 转发 WebServer 收到的 NOTIFY） */
    @Override
    public void onDlnaEvent(String lastChangeXml) {
        // 事件里没有 CurrentTrackURI（实测），只当触发器——唤醒后 pollOnce 会拉 GetMediaInfo
        // v22: 回调可能由多个 NOTIFY Handler 线程并发进入，计数与唤醒放在同一临界区
        synchronized (pollLock) {
            eventPending = true;
            eventCount++;
            pollLock.notifyAll();
        }
    }

    /** 轮询一次：取直链 + 元数据 + 入库 */
    private void pollOnce() {
        String media = soap("GetMediaInfo");
        if (media == null || media.isEmpty()) return;

        String uri = match(media, "CurrentURI");
        if (uri.isEmpty()) return;
        uri = htmlUnescape(uri).trim();
        if (!uri.startsWith("http")) return;
        // v10: 若是"电视播放"按钮切过去的本机文件流(18090)，跳过——否则会被当新片重复下载
        if (uri.contains(":18090/")) return;

        // 补充元数据：标题、时长、封面
        String title = "", duration = "", image = "";
        int posSec = -1;
        String pos = soap("GetPositionInfo");
        if (pos != null && !pos.isEmpty()) {
            // SOAP 里 <dc:title> 被转义成 &lt;dc:title&gt;，整体反转义后再匹配
            String decoded = htmlUnescape(pos);
            title = htmlUnescape(match(decoded, "dc:title")).trim();
            duration = match(decoded, "TrackDuration").trim();
            image = htmlUnescape(match(decoded, "upnp:albumArtURI")).trim();
            posSec = parseHms(match(decoded, "RelTime").trim());
        }
        // v10 细节观察: 服务销毁后不再入库/触发下载——soap 返回后、入库前检查 stopping
        if (stopping) return;

        // build 143: 时长回填钩子——首轮入库时电视常报 00:00:00（媒体尚未解析）；
        // 播放/下载期间 pollOnce 仍在跑，电视一旦报出真实时长就在这里补上（仅旧值空/0 才覆盖）。
        // 不经过 store.add，因此不 touch、不改 record_date；电视报 0 的 HLS 源不会命中。
        if (parseHms(duration) > 0) store.fillDurationIfMissing(uri, duration);

        // 同一个 URI 且播放进度连续前进 = 同一段播放，不重复 touch、不重复保存/推送。
        // 进度倒退或明显跳变 = 重新播放/拖动，允许再 touch 一次；拿不到进度时最多 60 秒兜底一次。
        // HHZ.3 S1: 这里的 lastUri / lastPosSec 表示「最近一次**成功提交**」，不是「最近观察」。
        // 旧实现在 store.add() 之前就更新，一旦 add 因写盘失败回滚（A04），
        // 下次同 URI 同进度会被判成「同一段播放」直接 return，这条投屏永远不再入库
        // （实测：移除写入障碍后连轮询六次仍零记录，直到进度推进到第 30 秒才入库）。
        long nowMs = System.currentTimeMillis();
        // v4 P3-8: URI 变化即重置元数据补全计数——不论是否新增记录。
        // 旧实现只在 isNew 分支重置：用户重新投一个「已存在」的 URL 时 isNew=false，
        // fillAttempts 沿用上一次会话耗尽的 2，导致本次会话标题/时长永久补全不了。
        if (!uri.equals(lastUri)) fillAttempts = 0;
        boolean quietFill = false; // 复审 P2-1(v3): 本轮是否为「同会话仅补全元数据」
        if (uri.equals(lastUri)) {
            // build 119: 进度窗口改为按「距上次提交的经过时间」放宽。
            // 旧实现写死 20 秒，是按固定 10 秒轮询设计的；改成事件驱动 + 60 秒兜底后，
            // 正常播放的进度推进（60s）会超过 20s 被误判成「拖动跳变」，
            // 导致每次兜底轮询都白 touch 一次（改时间戳 + 落盘 + SSE 全量刷新）。
            // 现在允许「推进量 ≤ 经过秒数 + 20s 抖动」，进度倒退仍判为重播/拖动。
            long elapsedSec = lastFallbackTouch > 0
                    ? (nowMs - lastFallbackTouch) / 1000L : 10L;
            if (elapsedSec < 0) elapsedSec = 0;
            if (elapsedSec > 600) elapsedSec = 600; // 长时间无提交后别把窗口放得太大
            boolean sameSession = posSec >= 0 && lastPosSec >= 0
                    && posSec >= lastPosSec && posSec - lastPosSec <= elapsedSec + 20;
            boolean fallbackQuiet = posSec < 0 && nowMs - lastFallbackTouch < 60000L;
            // 复审 P2-7: 同一 URI 且进度连续本身足以判定同一会话，元数据缺失不再作为"必须重复 touch"的理由。
            // 复审 P2-1(v3): 但首轮元数据（标题/时长）可能尚未就绪，永久 return 会让记录停在 (无标题)、
            // 影响下载文件名并互相冲突。这里允许每会话最多 2 次"仅补全元数据"的 add()
            // （重复 URL 走 fillMissing，不新增、不触发下载），之后仍按 quiet 处理。
            if (sameSession || fallbackQuiet) {
                // build 160（v37 P2-05）：以「已保存记录还缺什么、本轮能补什么」决定是否补全，
                // 不再看本次 SOAP 值——旧口径下标题与时长同轮到达时（时长已先被 L165 回填）
                // metaMissing 判 false 提前 return，标题永远进不了记录。
                // fillAttempts 上限与 quietFill 语义不变：不更新进度基线、不触发下载、不改投屏时间与排序。
                boolean metaMissing = store.metaMissingFor(uri, title, duration, image);
                if (metaMissing && fillAttempts < 2) {
                    fillAttempts++;
                    quietFill = true; // 继续往下补全，但不更新进度基线、不触发下载
                } else {
                    return;
                }
            }
        }

        JSONObject info = new JSONObject();
        try {
            info.put("video_url", uri);
            info.put("title", title.isEmpty() ? "(无标题)" : title);
            info.put("duration", duration);
            info.put("site_id", detectSite(uri));
            info.put("image_url", image);
            info.put("record_date", dateFmt.format(new Date()));
            info.put("state", "POLL");
            // P2-4B: 局域网地址的投屏只记录不下载（已在局域网内，无需占空间下载）
            info.put("lan_only", isLanUrl(uri));
        } catch (Exception e) {
            return;
        }
        // v18 P3-1: 刚删过的 URL 10 分钟内不再重建重下——电视还在播该 CurrentURI，
        // 删除记录后若立即重建会整片重下（8GB 长片灾难、抵消刚释放的空间）。
        // v20 P3-1: 例外——进度回退（从头重播）说明用户主动重投，清掉 tombstone 放行；
        // 跳过日志按 1 分钟节流，用 URI 短哈希不再打恒为 #0 的 id。
        if (store.isRecentlyDeleted(uri)) {
            boolean repost = posSec >= 0 && lastPosSec >= 0 && posSec < lastPosSec;
            if (repost) {
                store.clearDeleted(uri);
                Log.i("CastList", "poll: repost from start (" + uriHash(uri) + ") — tombstone cleared");
            } else {
                if (System.currentTimeMillis() - lastTombstoneLog > 60L * 1000) {
                    lastTombstoneLog = System.currentTimeMillis();
                    Log.i("CastList", "poll: recently deleted (" + uriHash(uri) + ") — skip rebuild");
                }
                return;
            }
        }
        // v4: 新片入库后立即触发自动下载（边投边下，抢直链时效）
        // store.add 返回 true 表示新 URL（去重后首次出现），此时才下载
        // build 170（v38 P2-05）：同会话静默补全元数据（quietFill）只 fillMissing，不 touch
        // （不改投屏时间、不移到列表末尾）；真正重投/进度回退才更新时间并置顶。
        boolean isNew = store.add(info, !quietFill);
        if (store.lastAddFailed()) {
            // HHZ.3 S1: 写盘失败已回滚 → **不更新**去重状态，下次轮询必须重试
            Log.w("CastList", "poll: 入库写盘失败，保留去重状态待重试: " + uriHash(uri));
            return;
        }
        if (isNew) {
            // 新 URI：换会话，重置补全计数并更新进度基线
            fillAttempts = 0;
            lastUri = uri;
            lastPosSec = posSec;
            lastFallbackTouch = nowMs;
            // P2-4B: 局域网投屏只记录不下载
            if (info.optBoolean("lan_only", false)) {
                Log.i("CastList", "LAN cast #" + info.optInt("id") + " — 只记录不下载: " + uriHash(uri));
            } else if (webServer != null) {
                String newId = String.valueOf(info.optInt("id"));
                Log.i("CastList", "auto download triggered for #" + newId);
                webServer.startDownload(newId, info);
            } else {
                // v22: 新片入库但 webServer 为 null（服务停止中）——此前静默，#484 案例无法排查
                Log.w("CastList", "new cast #" + info.optInt("id") + " recorded but webServer null — download skipped");
            }
        } else if (!quietFill) {
            // 同 URI 但进度跳变（重新播放/拖动）：更新基线，避免下一轮反复 touch（原行为）。
            lastUri = uri;
            lastPosSec = posSec;
            lastFallbackTouch = nowMs;
        }
        // 复审 P2-1(v3): quietFill 分支——fillMissing 已在 add() 内完成，
        // 不更新进度基线、不触发下载，避免每 10 秒重复 touch。
    }

    /**
     * build 49 (R6): 外部投屏检测三态。
     * - UNKNOWN：soap 无响应（开机 DLNA 尚未就绪）——不能当空闲，须让调用方重试；
     * - ACTIVE ：正在播放外部投屏（非本机 18090 文件）——不能再切源打断用户；
     * - IDLE   ：已拿到响应且确认无外部投屏——可安全自动重播。
     * 旧实现把 UNKNOWN 当 false（空闲），开机首轮超时就会切源；
     * 但简单地一律 return true 又会让 3 次重试失效，故改为三态。
     */
    public enum PlaybackState { UNKNOWN, ACTIVE, IDLE }

    public PlaybackState externalPlaybackState() {
        String media = soap("GetMediaInfo");
        if (media == null || media.isEmpty()) return PlaybackState.UNKNOWN;
        String uri = htmlUnescape(match(media, "CurrentURI")).trim();
        if (uri.startsWith("http") && !uri.contains(":18090/")) return PlaybackState.ACTIVE;
        return PlaybackState.IDLE;
    }

    /** 调用一个无参 AVTransport SOAP 动作，返回原始响应文本 */
    private String soap(String action) {
        // CR-03: 服务销毁时会中断本线程。SOAP 单次最长可阻塞 4s+4s，
        // 这里先看中断标志，避免销毁后还多跑一整轮网络调用。
        if (Thread.currentThread().isInterrupted()) return "";
        // build 118: 控制地址由 DlnaLocator 发现，不再硬编码 39620
        String ctrlUrl = locator.controlUrl();
        if (ctrlUrl == null || ctrlUrl.isEmpty()) {
            logUnreachable("locator 未发现 DLNA 服务");
            return "";
        }
        String body = "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                + "<u:" + action + " xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                + "<InstanceID>0</InstanceID></u:" + action + "></s:Body></s:Envelope>";
        HttpURLConnection conn = null;
        try {
            URL url = new URL(ctrlUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            conn.setRequestProperty("SOAPACTION", String.format(SOAP_ACTION_PREFIX, action));
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();

            // build 154 (N-1): 先读状态码 —— 服务端回了 4xx/5xx 说明「设备在线、这次动作被拒」，
            // 不能和「设备不可达」混为一谈。旧实现直接 getInputStream()，4xx/5xx 会抛
            // IOException 被当成不可达 ⇒ 白白触发一次重新发现 + 退订重订（服务端空闲时
            // GetMediaInfo 常回 500，于是每 10 秒空转一轮）。
            int code = conn.getResponseCode();
            InputStream is = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            if (is == null) is = new ByteArrayInputStream(new byte[0]);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            is.close();
            if (code >= 400) {
                // 设备有响应，只是服务返回错误状态 —— 不是不可达，不触发重新发现
                logServiceError(action, code);
                return "";
            }
            return new String(baos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            // build 118: 旧实现在这里完全静默 —— 端口漂移后每 10 秒空转且无任何日志，
            // 排查时无从下手。现在按 1 分钟节流告警，并让 Locator 下次重新发现。
            logUnreachable("soap " + action + " 失败: " + e.getMessage());
            locator.invalidate();
            return "";
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** build 154 (N-1): 服务在线但返回错误状态（4xx/5xx）—— 与「不可达」分开记，
     *  且**不**触发 locator.invalidate()（设备明明在线，重新发现只是白折腾）。 */
    private void logServiceError(String action, int code) {
        long now = System.currentTimeMillis();
        if (now - lastServiceErrLog > 60L * 1000) {
            lastServiceErrLog = now;
            Log.w("CastList", "poll: DLNA 返回错误状态 " + code + "（soap " + action + "）——设备在线，不重新发现");
        }
    }

    /** build 118: DLNA 不可达告警，按 1 分钟节流 */
    private void logUnreachable(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastUnreachableLog > 60L * 1000) {
            lastUnreachableLog = now;
            Log.w("CastList", "poll: DLNA unreachable — " + msg);
        }
    }

    /** DLNA RelTime / TrackDuration：HH:MM:SS → 秒；解析失败返回 -1。
     *  build 145（v31 P4-1/P4-3）：口径统一到 {@link Store#hmsSeconds}（long 防溢出、分秒 <60、兼容小数秒）。 */
    private static int parseHms(String s) {
        return Store.hmsSeconds(s);
    }

    /** v44: 固定几个标签的 Pattern 缓存，避免每次轮询重新编译 */
    // 复审 P2-6: poll 线程与 resume 线程都会调用 match()，HashMap 并发 get/put
    // 无内存可见性保证；标签集合固定（无界增长风险为零），直接预编译更简单，
    // 这里最小改动为 ConcurrentHashMap。
    private static final Map<String, Pattern> TAG_PATTERNS = new ConcurrentHashMap<String, Pattern>();

    /** 正则取 XML 标签内容（支持带属性的标签，如 &lt;res ...&gt;） */
    private static String match(String xml, String tag) {
        if (xml == null) return "";
        Pattern p = TAG_PATTERNS.get(tag);
        if (p == null) {
            p = Pattern.compile("<" + Pattern.quote(tag) + "(?:\\s[^>]*)?>(.*?)</"
                    + Pattern.quote(tag) + ">", Pattern.DOTALL);
            TAG_PATTERNS.put(tag, p); // 固定几个标签，不构成无界增长
        }
        Matcher m = p.matcher(xml);
        return m.find() ? m.group(1) : "";
    }

    /** HTML/XML 实体反转义（顺序：先 &amp; 之外的，最后 &amp;） */
    private static String htmlUnescape(String s) {
        if (s == null) return "";
        return s.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    /** 根据直链域名推断站点 */
    private static String detectSite(String url) {
        String u = url.toLowerCase();
        // bilibili 放最前：它的 m3u8/直链域名含 bilivideo/biliapi，避免被下面的 hls 兜底抢走
        if (u.contains("bilibili") || u.contains("bilivideo") || u.contains("biliapi")) return "bilibili";
        if (u.contains("bdxiguavod") || u.contains("ixigua") || u.contains("xigua")) return "xigua";
        if (u.contains("qiyi") || u.contains("iqiyi")) return "iqiyi";
        if (u.contains("douyin") || u.contains("toutiao") || u.contains("bytedance")) return "douyin";
        if (u.contains("m3u8")) return "hls";
        return "other";
    }

    /** P2-4B: 直链是否为局域网/本机地址（192.168 / 10 / 172.16-31 / 127 / link-local）。
     *  局域网投屏只记录不下载——已在局域网内，无需占空间下载。 */
    private static boolean isLanUrl(String url) {
        if (url == null) return false;
        String host;
        try {
            host = new java.net.URL(url).getHost();
        } catch (Exception e) {
            return false;
        }
        if (host.isEmpty()) return false;
        if (host.equals("localhost") || host.equals("127.0.0.1")) return true;
        String[] p = host.split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            if (a == 192 && b == 168) return true;
            if (a == 10) return true;
            if (a == 172 && b >= 16 && b <= 31) return true;
            if (a == 127) return true;
        } catch (Exception e) {}
        return false;
    }
}
