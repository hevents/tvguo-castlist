package com.tvguo.castlist;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 前台服务：APP 的核心载体。
 * 启动后常驻通知（绕过 Android 后台限制），并拉起两个线程：
 *   1) WebServer  —— 局域网 HTTP 服务（列表页 + 下载接口）
 *   2) PollThread —— 每 10 秒轮询本机 DLNA，抓 CurrentURI 入库
 */
public class MainService extends Service {
    private static final String CHANNEL_ID = "castlist_channel";
    private WebServer webServer;
    private Poller poller;
    private Thread pollThread;
    private Thread resumeThread; // CR-03: 保存引用，销毁时一并中断
    private volatile boolean running = false;
    /** 只做一次自动重播：static 防止 onCreate 多次调用（如广播重复启动）重复切源；
     *  v5 P2-6: 工作线程写、主线程 onCreate 读，加 volatile 保证可见性（不改静态语义、不持久化） */
    private static volatile boolean resumeDone = false;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i("CastList", "MainService onCreate");
        startForegroundNotify();
        running = true;

        // 1) 启动 HTTP 服务线程
        // 复审 P1-2(v3): 改调 webServer.start()——内部把 running 置位与线程创建放进同步块，
        // 避免 stop() 先到时 run() 又把 running 重新置 true 导致僵尸 ServerSocket 占住 18090。
        webServer = new WebServer(this);
        webServer.start();

        // 2) 启动 DLNA 轮询线程（传入 webServer，抓到新片时自动触发下载）
        poller = new Poller(this, webServer);
        pollThread = new Thread(poller, "castlist-poll");
        pollThread.start();

        // 3) v11 开机自动重播：延时等 DLNA/网络起来后，把最近下载的本地文件投回电视。
        //    v16: 受网页开关控制（默认开）；关闭时连线程都不起，彻底不打扰。
        //    仅在本次进程内执行一次；若开机后用户已在投新片则跳过，避免打断。
        if (!resumeDone && Store.getInstance(getApplicationContext()).isResumeOnBoot()) {
            // v4 P2-6: 不再在「启动线程之前」就置位。旧实现首轮 ACTIVE 提前返回或
            // 3 次 UNKNOWN 耗尽时，本进程内再也不会重播；而进程被杀重建后又无条件重播，
            // 语义取决于进程有没有被杀。改为在「重播成功 / 明确放弃」时才置位。
            resumeThread = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        Thread.sleep(20000); // 开机后 DLNA 服务约需数十秒就绪
                        for (int attempt = 0; attempt < 3; attempt++) {
                            if (!running) return;
                            if (!Store.getInstance(getApplicationContext()).isResumeOnBoot()) {
                                // v16: 20 秒等待期间用户可能已在网页关掉开关，这里再查一次
                                Log.i("CastList", "auto resume skipped: disabled by setting");
                                resumeDone = true; // v4 P2-6: 已关闭则明确放弃
                                return;
                            }
                            // build 49 (R6): 三态守卫。ACTIVE 退出、UNKNOWN 进入下一次
                            // attempt（首轮 DLNA 超时不再误判空闲切源）、IDLE 才重播。
                            if (poller != null) {
                                Poller.PlaybackState state = poller.externalPlaybackState();
                                if (state == Poller.PlaybackState.ACTIVE) {
                                    Log.i("CastList", "auto resume skipped: external cast active");
                                    resumeDone = true; // v4 P2-6: 明确放弃，避免进程重建后打断用户投屏
                                    return;
                                }
                                if (state == Poller.PlaybackState.UNKNOWN) {
                                    Log.i("CastList", "auto resume deferred: DLNA state unknown, attempt "
                                            + (attempt + 1) + "/3");
                                    try { Thread.sleep(10000); } catch (InterruptedException e) { return; }
                                    continue;
                                }
                            }
                            String fn = webServer.resumeLastPlayed();
                            if (fn != null) {
                                Log.i("CastList", "auto resume done: " + fn);
                                resumeDone = true; // v4 P2-6: 真正重播成功后再置位
                                return;
                            }
                            try { Thread.sleep(10000); } catch (InterruptedException e) { return; }
                        }
                        // v4 P2-6: 3 次 UNKNOWN/无可播文件后放弃本次开机重播，避免每次重建都重试。
                        resumeDone = true;
                    } catch (InterruptedException e) {
                        Log.i("CastList", "auto resume interrupted");
                    }
                }
            }, "castlist-resume");
            resumeThread.start();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 被系统杀掉后自动重建，提高存活率
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        running = false;
        // CR-03: 旧实现只停 HTTP 服务，从不中断 pollThread。Poller.run() 的退出条件
        // 只有 Thread.currentThread().isInterrupted()，所以服务被 stopService 或
        // START_STICKY 重建后，旧轮询线程会一直常驻：每 10 秒继续向 127.0.0.1:39620
        // 发 SOAP、持有旧 WebServer 引用无法回收，并与新实例共享同一个 Store 单例
        // 竞争写入；每重建一次就多一个常驻线程。这里显式中断两个线程。
        if (pollThread != null) pollThread.interrupt();
        if (resumeThread != null) resumeThread.interrupt();
        if (webServer != null) webServer.stop();
        super.onDestroy();
    }

    /** 建立前台服务通知（Android 8+ 必须带通知，否则 startForeground 会崩） */
    private void startForegroundNotify() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "投屏列表服务", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("局域网投屏列表 HTTP 服务");
            nm.createNotificationChannel(ch);
        }

        Intent open = new Intent(this, MainActivity.class);
        int flag = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flag |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flag);

        Notification n;
        if (Build.VERSION.SDK_INT >= 26) {
            n = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("投屏列表运行中")
                    .setContentText("浏览器打开 http://" + getLocalIp() + ":18090")
                    .setSmallIcon(android.R.drawable.ic_menu_save)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();
        } else {
            n = new Notification.Builder(this)
                    .setContentTitle("投屏列表运行中")
                    .setSmallIcon(android.R.drawable.ic_menu_save)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();
        }
        startForeground(1001, n);
    }

    /** 获取本机局域网 IP（DHCP 换 IP 后通知也会自动显示新地址） */
    private String getLocalIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    // 过滤回环、IPv6、链路本地地址
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address
                            && !a.isLinkLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "192.168.1.1"; // 兜底（通用示例地址）
    }
}
