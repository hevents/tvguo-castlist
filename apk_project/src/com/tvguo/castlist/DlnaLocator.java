package com.tvguo.castlist;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.Enumeration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DLNA 服务发现层（build 118）。
 *
 * 背景：旧实现把 DLNA 控制端口硬编码成 39620（Poller.PORT / WebServer.soapDlna），
 * 2026-12-25 实测设备 DLNA 服务已漂到 39630，39620/39621 无监听 →
 * Poller 每 10 秒连死端口静默 return（soap 内部吞异常），投屏不再入库、也不再自动下载；
 * playOnTv() / resumeLastPlayed() 一并失效。
 *
 * 实测结论（设备侧 dalvikvm 探针，电视果6(428) / Android 11 / eth1 192.168.0.104）：
 *   - 主动 M-SEARCH（DatagramSocket / MulticastSocket+绑网卡+开回环 / 单播到自己 IP）→ **0 条自己**
 *     只收到路由器 192.168.0.1 的 igd.xml。服务不回本机源地址的查询（自发现防回环）。
 *   - joinGroup(239.255.255.250:1900) **被动听 NOTIFY** → 30s 收到 24 条，LOCATION 带端口，可靠。
 *   - description.xml 的 controlURL / eventSubURL 都是**相对路径**，必须用 URLBase
 *     （实测为 http://127.0.0.1:39630）或 LOCATION 的 origin 拼成绝对地址。
 *   - 本机访问 127.0.0.1:39630 与 192.168.0.104:39630 均 200。
 *
 * 因此发现策略（主 → 兜底）：
 *   1) 被动 NOTIFY 监听（主路径，常驻线程，端口变了会自动重新解析）
 *   2) 主动 M-SEARCH（兜底，实测拿不到自己，但换网络环境/服务实现时可能有效）
 *   3) 端口探测 39620/39621/39630/39631（兜底，GET /description.xml 校验含 AVTransport）
 *
 * 解析结果缓存为绝对 URL；调用方连续失败时调 {@link #invalidate()} 触发重新发现。
 */
public class DlnaLocator {
    private static final String TAG = "CastList";

    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    /** 端口探测候选：历史 39620/39621，当前实测 39630/39631 */
    private static final int[] PROBE_PORTS = {39630, 39631, 39620, 39621};
    private static final String CTRL_PATH = "_urn:schemas-upnp-org:service:AVTransport_control";
    private static final String EVENT_PATH = "_urn:schemas-upnp-org:service:AVTransport_event";
    /** 重新发现的最小间隔，避免连续失败时每 10 秒都全量探测 */
    private static final long REDISCOVER_MIN_GAP_MS = 15000L;
    /** build 119: 到期前多久开始续订（租约 300s，提前 60s 续，留足重试余量） */
    private static final long RENEW_AHEAD_MS = 60000L;

    private static DlnaLocator instance;
    private static final Object LOCK = new Object();

    /** 事件回调：WebServer 收到 NOTIFY 后转给 Locator，再由 Locator 通知 Poller */
    public interface EventListener {
        void onDlnaEvent(String lastChangeXml);
    }

    private final Context ctx;
    /** 绝对地址，形如 http://127.0.0.1:39630/_urn:...AVTransport_control；未发现时为 null */
    private volatile String controlUrl;
    private volatile String eventSubUrl;
    /** 仅端口，便于日志与诊断 */
    private volatile int port = -1;
    private volatile long lastDiscoverMs = 0;
    private volatile boolean stopping = false;
    private Thread notifyThread;
    /** 当前监听 socket 的引用：stop() 时 close 掉，让阻塞中的 receive 立即抛异常退出 */
    private volatile MulticastSocket listenSocket;
    private WifiManager.MulticastLock multicastLock;

    // ---- build 119: 事件订阅状态 ----
    /** 本机回调地址（DLNA 服务把 NOTIFY 推到这里，由 WebServer 的 NOTIFY 路由接收） */
    static final String CALLBACK_PATH = "/upnp-cb";
    private volatile String sid = "";
    /** 订阅租约到期时间（毫秒），到期前续订 */
    private volatile long subExpireMs = 0;
    private volatile Thread subThread;
    private volatile EventListener eventListener;
    /** 回调去重：同一份 LastChange 不重复触发（服务可能重推） */
    private volatile String lastEventKey = "";
    private volatile long lastEventMs = 0;
    /** build 119: 累计事件数（诊断用） */
    private volatile int eventCount = 0;

    private DlnaLocator(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public static DlnaLocator get(Context ctx) {
        synchronized (LOCK) {
            if (instance == null) instance = new DlnaLocator(ctx);
            return instance;
        }
    }

    /**
     * 启动常驻 NOTIFY 监听线程 + 立即尝试一次解析（不等 NOTIFY）。
     * 由 MainService.onCreate 调用；重复调用安全。
     */
    public void start() {
        // START_STICKY 重建时旧线程可能还没退出：先让它收尾，避免两个监听线程同时抢 1900
        if (notifyThread != null && notifyThread.isAlive()) {
            stop();
            try { notifyThread.join(2000); } catch (InterruptedException e) { /* ignore */ }
        }
        stopping = false;
        // 立即解析一次：NOTIFY 可能几十秒才来，开机不能干等
        new Thread(new Runnable() {
            @Override public void run() {
                try { ensureResolved(); } catch (Throwable t) {
                    Log.w(TAG, "locator initial resolve failed: " + t);
                }
            }
        }, "castlist-locate").start();

        notifyThread = new Thread(new Runnable() {
            @Override public void run() { listenNotify(); }
        }, "castlist-ssdp");
        notifyThread.setDaemon(true);
        notifyThread.start();

        // build 119: 事件订阅线程（SUBSCRIBE + 续订 + 失败重订阅）
        startSubscription();
    }

    /** MainService.onDestroy 调用 */
    public void stop() {
        stopping = true;
        if (notifyThread != null) notifyThread.interrupt();
        // interrupt 打不断阻塞的 DatagramSocket.receive，必须 close socket 才能立即退出
        MulticastSocket ms = listenSocket;
        if (ms != null) {
            try { ms.close(); } catch (Exception e) { /* ignore */ }
        }
        releaseMulticastLock();
        stopSubscription();
    }

    /** 调用方（Poller / soapDlna）连续失败时调用，下次访问触发重新发现 */
    public void invalidate() {
        controlUrl = null;
        eventSubUrl = null;
        port = -1;
        // build 119: 地址变了，旧订阅必然失效，让订阅线程重新订阅
        sid = "";
        subExpireMs = 0;
    }

    /** build 119: 注册事件监听者（Poller 注册后，收到 NOTIFY 会被回调） */
    public void setEventListener(EventListener l) {
        this.eventListener = l;
    }

    /** build 119: 订阅是否生效（供 Poller 决定轮询兜底频率与日志） */
    public boolean isSubscribed() {
        return !sid.isEmpty() && System.currentTimeMillis() < subExpireMs;
    }

    /**
     * 取 AVTransport 控制地址（绝对 URL）。未发现时同步触发一次发现。
     * @return null 表示本轮未发现到 DLNA 服务
     */
    public String controlUrl() {
        if (controlUrl != null) return controlUrl;
        return ensureResolved() ? controlUrl : null;
    }

    /** 取事件订阅地址（绝对 URL），未发现时返回 null */
    public String eventSubUrl() {
        if (eventSubUrl != null) return eventSubUrl;
        ensureResolved();
        return eventSubUrl;
    }

    /** 当前发现的端口，未发现返回 -1（仅用于日志） */
    public int port() { return port; }

    // ------------------------------------------------------------------ 发现

    /** 按 主→兜底 顺序尝试；命中即缓存并返回 true */
    private synchronized boolean ensureResolved() {
        if (controlUrl != null) return true;
        long now = System.currentTimeMillis();
        if (now - lastDiscoverMs < REDISCOVER_MIN_GAP_MS) return false; // 节流
        lastDiscoverMs = now;

        // 1) 主动 M-SEARCH（实测在电视果本机拿不到自己，保留作兜底，换环境时可能有效）
        String loc = activeSearch();
        if (loc != null && resolveFromLocation(loc)) {
            Log.i(TAG, "locator: found via M-SEARCH, port=" + port);
            return true;
        }

        // 2) 端口探测兜底（GET /description.xml 校验含 AVTransport）
        for (int i = 0; i < PROBE_PORTS.length; i++) {
            int p = PROBE_PORTS[i];
            String base = "http://127.0.0.1:" + p;
            if (resolveFromLocation(base + "/description.xml")) {
                Log.i(TAG, "locator: found via port probe, port=" + port);
                return true;
            }
        }
        Log.w(TAG, "locator: DLNA not found (M-SEARCH + port probe failed)");
        return false;
    }

    /**
     * 主动 M-SEARCH：向组播组发查询并收集 LOCATION。
     * @return 第一个属于本机（非路由器等其它设备）的 LOCATION；无则 null
     */
    private String activeSearch() {
        MulticastSocket s = null;
        try {
            s = new MulticastSocket();
            s.setSoTimeout(2500);
            s.setReuseAddress(true);
            s.setLoopbackMode(false); // 允许回环
            NetworkInterface ni = pickInterface();
            if (ni != null) s.setNetworkInterface(ni);
            byte[] body = ("M-SEARCH * HTTP/1.1\r\nHOST: " + SSDP_ADDR + ":" + SSDP_PORT + "\r\n"
                    + "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: ssdp:all\r\n\r\n").getBytes("UTF-8");
            s.send(new DatagramPacket(body, body.length,
                    InetAddress.getByName(SSDP_ADDR), SSDP_PORT));

            byte[] buf = new byte[8192];
            long end = System.currentTimeMillis() + 2500;
            while (System.currentTimeMillis() < end && !stopping) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    s.receive(p);
                    String t = new String(p.getData(), 0, p.getLength(), "UTF-8");
                    String loc = headerOf(t, "LOCATION");
                    if (loc.isEmpty()) continue;
                    // 只认本机回环/本机 LAN 地址的 LOCATION，跳过路由器等其它设备
                    if (isLocalLocation(loc)) return loc;
                } catch (SocketTimeoutException e) {
                    break;
                } catch (Exception e) {
                    break;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "locator M-SEARCH failed: " + e);
        } finally {
            if (s != null) {
                try { s.close(); } catch (Exception e) { /* ignore */ }
            }
        }
        return null;
    }

    /** LOCATION 的 host 是否指向本机（回环或本机任一网卡的地址） */
    private boolean isLocalLocation(String loc) {
        try {
            String host = new URL(loc).getHost();
            if (host == null || host.isEmpty()) return false;
            if ("127.0.0.1".equals(host) || "localhost".equals(host)) return true;
            try {
                Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
                while (en.hasMoreElements()) {
                    Enumeration<InetAddress> ads = en.nextElement().getInetAddresses();
                    while (ads.hasMoreElements()) {
                        if (host.equals(ads.nextElement().getHostAddress())) return true;
                    }
                }
            } catch (Exception e) { /* 枚举失败则按非本机处理 */ }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 拉取设备描述并解析出 AVTransport 的 controlURL / eventSubURL，缓存绝对地址。
     * @param location description.xml 的绝对地址（也可能只给到 origin，见 resolveFromBase）
     * @return 解析并验证成功返回 true
     */
    private boolean resolveFromLocation(String location) {
        try {
            URL u = new URL(location);
            String xml = httpGet(u.toString(), 4000);
            if (xml == null || xml.isEmpty()) return false;
            if (xml.indexOf("AVTransport") < 0) return false; // 不是我们要的设备

            String base = extractTag(xml, "URLBase");
            if (base.isEmpty()) {
                // 无 URLBase → 用 LOCATION 的 origin（scheme://host:port）
                base = origin(u);
            }
            base = trimSlash(base);

            // controlURL / eventSubURL 在描述里是相对路径；取 AVTransport 那个 service 块
            String ctrl = absolute(base, extractServiceUrl(xml, "AVTransport", "controlURL"), CTRL_PATH);
            String evt = absolute(base, extractServiceUrl(xml, "AVTransport", "eventSubURL"), EVENT_PATH);

            // 验证：向 controlURL 发一次 GetMediaInfo，能通才算数（回环优先，失败再试 LOCATION host）
            if (!verify(ctrl)) {
                String altBase = trimSlash(origin(u));
                String alt = absolute(altBase,
                        extractServiceUrl(xml, "AVTransport", "controlURL"), CTRL_PATH);
                if (!verify(alt)) return false;
                ctrl = alt;
                evt = absolute(altBase,
                        extractServiceUrl(xml, "AVTransport", "eventSubURL"), EVENT_PATH);
            }

            this.controlUrl = ctrl;
            this.eventSubUrl = evt;
            try { this.port = new URL(ctrl).getPort(); } catch (Exception e) { this.port = -1; }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 拼绝对地址：相对路径按 base 拼；已是绝对地址则原样返回 */
    private static String absolute(String base, String raw, String fallbackPath) {
        String p = raw == null ? "" : raw.trim();
        if (p.isEmpty()) p = fallbackPath;
        if (p.startsWith("http://") || p.startsWith("https://")) return p;
        while (p.startsWith("/")) p = p.substring(1);
        return base + "/" + p;
    }

    private static String trimSlash(String s) {
        String r = s.trim();
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        return r;
    }

    /** URL 的 scheme://host:port；端口缺省（-1）时按 80 补齐 */
    private static String origin(URL u) {
        int p = u.getPort();
        if (p <= 0) p = "https".equalsIgnoreCase(u.getProtocol()) ? 443 : 80;
        return u.getProtocol() + "://" + u.getHost() + ":" + p;
    }

    /** 发一次 GetMediaInfo 验证控制地址可用 */
    private boolean verify(String ctrlUrl) {
        if (ctrlUrl == null || ctrlUrl.isEmpty()) return false;
        HttpURLConnection conn = null;
        try {
            URL url = new URL(ctrlUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            conn.setRequestProperty("SOAPACTION",
                    "\"urn:schemas-upnp-org:service:AVTransport:1#GetMediaInfo\"");
            conn.setDoOutput(true);
            String body = "<?xml version=\"1.0\"?>"
                    + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                    + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                    + "<u:GetMediaInfo xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                    + "<InstanceID>0</InstanceID></u:GetMediaInfo></s:Body></s:Envelope>";
            conn.getOutputStream().write(body.getBytes("UTF-8"));
            int code = conn.getResponseCode();
            return code >= 200 && code < 400;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ------------------------------------------------------------ NOTIFY 监听

    /**
     * 常驻被动监听 SSDP NOTIFY。实测这是本机唯一可靠的自发现手段。
     * LOCATION 与当前缓存不同（端口漂移 / 服务重启）时重新解析。
     */
    private void listenNotify() {
        Log.i(TAG, "locator: NOTIFY listener started");
        while (!stopping && !Thread.currentThread().isInterrupted()) {
            MulticastSocket ms = null;
            try {
                acquireMulticastLock();
                ms = new MulticastSocket(null);
                ms.setReuseAddress(true);   // 必须先于 bind：本机 DLNA 服务已占 :::1900
                ms.bind(new InetSocketAddress(SSDP_PORT));
                ms.setSoTimeout(15000);
                ms.joinGroup(InetAddress.getByName(SSDP_ADDR));
                listenSocket = ms; // 交给 stop() 持有，close 可立即打断 receive

                byte[] buf = new byte[8192];
                while (!stopping && !Thread.currentThread().isInterrupted()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        ms.receive(p);
                        String t = new String(p.getData(), 0, p.getLength(), "UTF-8");
                        if (!t.toUpperCase().startsWith("NOTIFY")) continue;
                        String loc = headerOf(t, "LOCATION");
                        if (loc.isEmpty() || !isLocalLocation(loc)) continue;
                        // 端口没变就不重复解析（NOTIFY 每几秒一条，避免无谓 IO）
                        int p2 = portOf(loc);
                        if (p2 > 0 && p2 == port && controlUrl != null) continue;
                        Log.i(TAG, "locator: NOTIFY location changed, re-resolving (port " + port + " -> " + p2 + ")");
                        invalidate();
                        lastDiscoverMs = 0; // NOTIFY 触发的解析不受节流限制
                        if (resolveFromLocation(loc)) {
                            Log.i(TAG, "locator: resolved via NOTIFY, port=" + port);
                        }
                    } catch (SocketTimeoutException e) {
                        // 15s 无 NOTIFY 属正常（alive 周期可能更长），继续听
                    }
                }
            } catch (Exception e) {
                if (!stopping) Log.w(TAG, "locator NOTIFY loop error: " + e);
            } finally {
                listenSocket = null;
                if (ms != null) {
                    try { ms.close(); } catch (Exception e) { /* ignore */ }
                }
                releaseMulticastLock();
            }
            if (stopping) break;
            // 绑定失败（端口被独占等）退避后重试
            try { Thread.sleep(5000); } catch (InterruptedException e) { break; }
        }
        Log.i(TAG, "locator: NOTIFY listener stopped");
    }

    /** WiFi 场景下不加 MulticastLock 会收不到组播包（有线 eth1 实测不需要，但保持兼容） */
    private void acquireMulticastLock() {
        try {
            if (multicastLock != null) return;
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            WifiManager.MulticastLock lk = wm.createMulticastLock("castlist-ssdp");
            lk.setReferenceCounted(false);
            lk.acquire();
            multicastLock = lk;
        } catch (Throwable t) {
            // 无权限或无 WiFi 服务时忽略——有线环境不需要锁
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Throwable t) { /* ignore */ }
        multicastLock = null;
    }

    /** 选一个 up 且支持组播的非回环网卡（实测设备只有 eth1 up） */
    private static NetworkInterface pickInterface() {
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            NetworkInterface fallback = null;
            while (en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) continue;
                if (ni.getInetAddresses().hasMoreElements()) return ni;
                if (fallback == null) fallback = ni;
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    private static int portOf(String loc) {
        try {
            int p = new URL(loc).getPort();
            return p > 0 ? p : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ 工具

    /** 取 HTTP 报文头字段值（大小写不敏感），无则空串 */
    private static String headerOf(String msg, String name) {
        if (msg == null) return "";
        String up = name.toUpperCase();
        String[] lines = msg.split("\r\n");
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            int c = l.indexOf(':');
            if (c <= 0) continue;
            if (l.substring(0, c).trim().toUpperCase().equals(up)) {
                return l.substring(c + 1).trim();
            }
        }
        return "";
    }

    private static String extractTag(String xml, String tag) {
        Matcher m = Pattern.compile("<" + Pattern.quote(tag) + "(?:\\s[^>]*)?>(.*?)</"
                + Pattern.quote(tag) + ">", Pattern.DOTALL).matcher(xml);
        return m.find() ? m.group(1).trim() : "";
    }

    /**
     * 从 description.xml 里取「含 serviceType 关键字的那个 service 块」的指定 URL 字段。
     * 逐个 &lt;service&gt; 块匹配，避免拿到 RenderingControl / QPlay 的同名字段。
     */
    private static String extractServiceUrl(String xml, String serviceKey, String field) {
        int idx = 0;
        while (true) {
            int s = xml.indexOf("<service>", idx);
            if (s < 0) return "";
            int e = xml.indexOf("</service>", s);
            if (e < 0) return "";
            String block = xml.substring(s, e);
            if (block.indexOf(serviceKey) >= 0) {
                return extractTag(block, field);
            }
            idx = e + 1;
        }
    }

    private static String httpGet(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 400) return null;
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            is.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ------------------------------------------------------- build 119 事件订阅

    /**
     * 启动订阅线程：SUBSCRIBE → 周期续订 → 失败重订阅 → stop 时 UNSUBSCRIBE。
     *
     * 实测（2026-12-25，电视果6(428) / DLNA 39630）：
     *   - 裸 socket SUBSCRIBE 返回 200 + `SID: uuid:…` + `TIMEOUT: Second-300`
     *     （HttpURLConnection 不支持 SUBSCRIBE 方法，会抛 ProtocolException，必须裸 socket）
     *   - 订阅成功后**立即**收到初始事件（SEQ 0）
     *   - 状态变化（SetAVTransportURI / Play）时收到 SEQ 1、2…
     *   - **LastChange 里没有 CurrentTrackURI / CurrentTrackMetaData**，只有
     *     TransportState / CurrentTrackDuration / RelativeTimePosition / TransportStatus 等。
     *     → 事件只能当**触发器**，收到后仍要调 GetMediaInfo + GetPositionInfo 取直链与标题。
     *   - UNSUBSCRIBE 返回 200。
     */
    private void startSubscription() {
        Thread t = subThread;
        if (t != null && t.isAlive()) return;
        subThread = new Thread(new Runnable() {
            @Override public void run() { subscriptionLoop(); }
        }, "castlist-sub");
        subThread.setDaemon(true);
        subThread.start();
    }

    private void stopSubscription() {
        Thread t = subThread;
        if (t != null) t.interrupt();
        // 尽力退订：失败无所谓，租约 300s 到期后服务自己会清
        try { unsubscribe(); } catch (Exception e) { /* ignore */ }
        sid = "";
        subExpireMs = 0;
    }

    private void subscriptionLoop() {
        Log.i(TAG, "locator: subscription thread started");
        while (!stopping && !Thread.currentThread().isInterrupted()) {
            try {
                String evt = eventSubUrl();
                if (evt == null || evt.isEmpty()) {
                    // 还没发现 DLNA（或已被 invalidate），等下一轮
                    sleepQuiet(5000);
                    continue;
                }
                long now = System.currentTimeMillis();
                // build 119: 必须在**到期前**续订。旧写法是 `now >= subExpireMs`（过期才续），
                // 会导致最后 60s 每 5s 空转一次，且真过期那一刻到续订成功之间有断档窗口。
                if (sid.isEmpty()) {
                    subscribe(evt);
                } else if (now >= subExpireMs - RENEW_AHEAD_MS) {
                    renew(evt);
                }
                // 睡到「该续订的时刻」；租约未知时按 240s
                long waitMs = subExpireMs - RENEW_AHEAD_MS - System.currentTimeMillis();
                if (waitMs < 5000L) waitMs = 5000L;
                if (waitMs > 240000L) waitMs = 240000L;
                sleepQuiet(waitMs);
            } catch (Exception e) {
                if (!stopping) Log.w(TAG, "locator subscription loop error: " + e);
                sleepQuiet(5000);
            }
            // sleepQuiet 被打断时会重新置位中断标志，这里再确认一次让线程及时退出
            if (Thread.currentThread().isInterrupted()) break;
        }
        Log.i(TAG, "locator: subscription thread stopped");
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 首次订阅：带 CALLBACK + NT；成功后记录 SID 与租约 */
    private void subscribe(String evtUrl) {
        String callback = "http://127.0.0.1:" + WebServer.HTTP_PORT + CALLBACK_PATH;
        String resp = rawEventRequest(evtUrl, "SUBSCRIBE",
                "CALLBACK: <" + callback + ">\r\n"
                        + "NT: upnp:event\r\n"
                        + "TIMEOUT: Second-300\r\n");
        if (resp == null || resp.isEmpty()) {
            Log.w(TAG, "locator: SUBSCRIBE no response");
            return;
        }
        String newSid = headerOf(resp, "SID");
        if (newSid.isEmpty()) {
            Log.w(TAG, "locator: SUBSCRIBE rejected: " + firstLine(resp));
            return;
        }
        sid = newSid;
        subExpireMs = System.currentTimeMillis() + parseTimeoutMs(resp, 300);
        Log.i(TAG, "locator: subscribed, timeout="
                + (subExpireMs - System.currentTimeMillis()) / 1000 + "s");
    }

    /** 续订：带 SID，不带 CALLBACK/NT */
    private void renew(String evtUrl) {
        String resp = rawEventRequest(evtUrl, "SUBSCRIBE",
                "SID: " + sid + "\r\nTIMEOUT: Second-300\r\n");
        if (resp == null || resp.isEmpty()) {
            Log.w(TAG, "locator: renew no response — will resubscribe");
            sid = "";
            return;
        }
        String newSid = headerOf(resp, "SID");
        if (newSid.isEmpty()) {
            // 服务不认这个 SID 了（重启/超时），清掉重新订阅
            Log.w(TAG, "locator: renew rejected (" + firstLine(resp) + ") — resubscribe");
            sid = "";
            return;
        }
        sid = newSid;
        subExpireMs = System.currentTimeMillis() + parseTimeoutMs(resp, 300);
        Log.i(TAG, "locator: renewed, timeout="
                + (subExpireMs - System.currentTimeMillis()) / 1000 + "s");
    }

    private void unsubscribe() {
        String s = sid;
        String evt = eventSubUrl;
        if (s.isEmpty() || evt == null || evt.isEmpty()) return;
        rawEventRequest(evt, "UNSUBSCRIBE", "SID: " + s + "\r\n");
        Log.i(TAG, "locator: unsubscribed");
    }

    /**
     * 发 SUBSCRIBE / UNSUBSCRIBE（裸 socket，HttpURLConnection 不支持这两个方法）。
     * @return 原始响应文本；失败返回 null
     */
    private String rawEventRequest(String evtUrl, String method, String extraHeaders) {
        Socket sock = null;
        try {
            URL u = new URL(evtUrl);
            int p = u.getPort() > 0 ? u.getPort() : 80;
            sock = new Socket();
            sock.connect(new InetSocketAddress(u.getHost(), p), 4000);
            sock.setSoTimeout(5000);
            String req = method + " " + u.getPath() + " HTTP/1.1\r\n"
                    + "HOST: " + u.getHost() + ":" + p + "\r\n"
                    + extraHeaders + "\r\n";
            OutputStream os = sock.getOutputStream();
            os.write(req.getBytes("UTF-8"));
            os.flush();
            InputStream is = sock.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            try {
                while ((n = is.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                    if (bo.size() > 8192) break;
                }
            } catch (SocketTimeoutException e) {
                // 服务回完头就挂住是常态（实测如此），已读到的内容足够解析 SID
            }
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Exception e) { /* ignore */ }
            }
        }
    }

    /** 解析 `TIMEOUT: Second-300`，返回毫秒；解析失败用默认值 */
    private static long parseTimeoutMs(String resp, int defSec) {
        String t = headerOf(resp, "TIMEOUT");
        if (t.isEmpty()) return defSec * 1000L;
        try {
            String v = t.trim();
            int sp = v.lastIndexOf('-');
            if (sp >= 0) v = v.substring(sp + 1);
            return Long.parseLong(v.trim()) * 1000L;
        } catch (Exception e) {
            return defSec * 1000L;
        }
    }

    private static String firstLine(String s) {
        if (s == null || s.isEmpty()) return "";
        int i = s.indexOf("\r\n");
        return i > 0 ? s.substring(0, i) : s;
    }

    /**
     * WebServer 收到 NOTIFY 回调时调用：解析出 LastChange 并转给监听者。
     * @param body NOTIFY 的 XML 正文（propertyset）
     */
    public void onNotifyBody(String body) {
        EventListener l = eventListener;
        if (l == null || body == null || body.isEmpty()) return;
        String lastChange = extractTag(body, "LastChange");
        if (lastChange.isEmpty()) return;
        // LastChange 内部是转义过的 <Event>…</Event>
        String ev = lastChange
                .replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
        // 去重：服务可能重推同一份事件；1 秒内相同内容只触发一次
        long now = System.currentTimeMillis();
        String key = ev.length() > 200 ? ev.substring(0, 200) : ev;
        if (key.equals(lastEventKey) && now - lastEventMs < 1000) return;
        lastEventKey = key;
        lastEventMs = now;
        // build 119: 事件计数 + 关键状态，便于确认事件链路真的通了（排查「订阅成功但没反应」）
        eventCount++;
        String state = attrOf(ev, "TransportState");
        Log.i(TAG, "locator: event #" + eventCount + " state=" + (state.isEmpty() ? "?" : state)
                + " listener=" + (l == null ? "null" : "ok"));
        try {
            l.onDlnaEvent(ev);
        } catch (Throwable t) {
            Log.w(TAG, "locator event listener error: " + t);
        }
    }

    /** 取 `<Tag val="x"/>` 里的 val 属性值，无则空串 */
    private static String attrOf(String xml, String tag) {
        int i = xml.indexOf("<" + tag);
        if (i < 0) return "";
        int gt = xml.indexOf('>', i);
        if (gt < 0) return "";
        String seg = xml.substring(i, gt);
        int v = seg.indexOf("val=\"");
        if (v < 0) return "";
        int e = seg.indexOf('"', v + 5);
        return e < 0 ? "" : seg.substring(v + 5, e);
    }

    /** build 119: 累计收到的事件数（诊断用） */
    public int eventCount() { return eventCount; }
}
