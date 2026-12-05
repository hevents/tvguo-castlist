package com.tvguo.castlist.mobile;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 同网段电视果探测器。
 * 两步：① SSDP M-SEARCH 找 UPnP 设备；② 本机 /24 网段并发扫 18090 端口。
 * 找到候选后必须用 /api/list 验证，避免误连到别的设备。
 */
public final class TvGuoDiscovery {

    private static final String TAG = "CastMobile";

    /** 探测结果回调（都在调用线程执行，UI 更新请自行切主线程） */
    public interface Listener {
        void onProgress(String msg);
    }

    private TvGuoDiscovery() {}

    /**
     * 同步探测，返回电视果 IP；找不到返回 null。
     * 必须在后台线程调用（含网络等待）。
     */
    public static String discover(Context ctx, Listener listener) {
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock lock = null;
        if (wm != null) {
            try {
                lock = wm.createMulticastLock("castlist_mobile");
                lock.setReferenceCounted(true);
                lock.acquire();
            } catch (Throwable ignored) {}
        }
        try {
            String found = bySsdp(listener);
            if (found != null) return found;

            if (listener != null) listener.onProgress("SSDP 未找到，扫描本机 /24 网段…");
            String prefix = localPrefix(wm);
            if (prefix == null) return null;
            return byScan(prefix, listener);
        } finally {
            if (lock != null) {
                try { lock.release(); } catch (Throwable ignored) {}
            }
        }
    }

    /** ① SSDP：发 M-SEARCH，从 LOCATION 里抠出 IP */
    private static String bySsdp(Listener listener) {
        if (listener != null) listener.onProgress("正在用 SSDP 搜索电视果…");
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            ds.setSoTimeout(1300);
            String req = "M-SEARCH * HTTP/1.1\r\n"
                    + "HOST: 239.255.255.250:1900\r\n"
                    + "MAN: \"ssdp:discover\"\r\n"
                    + "MX: 1\r\n"
                    + "ST: ssdp:all\r\n"
                    + "\r\n";
            byte[] data = req.getBytes("UTF-8");
            DatagramPacket query = new DatagramPacket(data, data.length,
                    InetAddress.getByName("239.255.255.250"), 1900);
            ds.send(query);

            Set<String> candidates = new HashSet<String>();
            long deadline = System.currentTimeMillis() + 2500;
            while (System.currentTimeMillis() < deadline) {
                try {
                    byte[] buf = new byte[4096];
                    DatagramPacket resp = new DatagramPacket(buf, buf.length);
                    ds.receive(resp);
                    String text = new String(resp.getData(), 0, resp.getLength(), "UTF-8");
                    String ip = extractIp(text);
                    if (ip != null) candidates.add(ip);
                } catch (java.net.SocketTimeoutException e) {
                    break;
                } catch (Exception ignored) {}
            }
            for (String ip : candidates) {
                if (verify(ip)) {
                    if (listener != null) listener.onProgress("SSDP 找到电视果 " + ip);
                    return ip;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "ssdp: " + e.getMessage());
        } finally {
            if (ds != null) ds.close();
        }
        return null;
    }

    /** 从 SSDP 响应文本里找 LOCATION: http://x.x.x.x:port/... 的 IP */
    private static String extractIp(String text) {
        String lower = text.toLowerCase();
        int pos = lower.indexOf("location:");
        if (pos < 0) return null;
        int end = text.indexOf('\n', pos);
        String line = text.substring(pos + 9, end > 0 ? end : text.length()).trim();
        try {
            URL u = new URL(line);
            String host = u.getHost();
            // 只接受内网地址，避免误连外网
            if (host.startsWith("192.168.") || host.startsWith("10.")
                    || host.startsWith("172.")) return host;
        } catch (Exception ignored) {}
        return null;
    }

    /** ② /24 并发扫 18090：先 TCP connect 快筛，再 HTTP 验证 */
    private static String byScan(String prefix, Listener listener) {
        ExecutorService pool = Executors.newFixedThreadPool(48);
        List<Future<String>> futures = new ArrayList<Future<String>>();
        for (int i = 1; i <= 254; i++) {
            final String ip = prefix + "." + i;
            futures.add(pool.submit(new Callable<String>() {
                @Override
                public String call() {
                    Socket s = new Socket();
                    try {
                        s.connect(new InetSocketAddress(ip, 18090), 350);
                    } catch (Exception e) {
                        return null;
                    } finally {
                        try { s.close(); } catch (Exception ignored) {}
                    }
                    return verify(ip) ? ip : null;
                }
            }));
        }
        String result = null;
        try {
            for (Future<String> f : futures) {
                String ip = f.get(6, TimeUnit.SECONDS);
                if (ip != null) { result = ip; break; }
            }
        } catch (Exception ignored) {
        } finally {
            pool.shutdownNow();
        }
        return result;
    }

    /** 用 /api/list 验证是不是我们的电视果服务 */
    private static boolean verify(String ip) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://" + ip + ":18090/api/list").openConnection();
            c.setConnectTimeout(1200);
            c.setReadTimeout(2500);
            if (c.getResponseCode() != 200) return false;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && bos.size() < 8192) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8").contains("\"records\"");
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 取本机 /24 前缀，例如 192.168.0。
     * 不能只读 WifiManager：电视果走以太网 eth1，WiFi IP 为 0。
     * 改为枚举所有网络接口，优先取 192.168 / 10 / 172 私网 IPv4。
     */
    private static String localPrefix(WifiManager wm) {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (!(a instanceof java.net.Inet4Address) || a.isLoopbackAddress()
                            || a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip.startsWith("192.168.") || ip.startsWith("10.")
                            || (ip.startsWith("172.") && isPrivate172(ip))) {
                        return ip.substring(0, ip.lastIndexOf('.'));
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "localPrefix(NetworkInterface): " + e.getMessage());
        }
        // 兜底：仍试一次 WifiManager（部分手机只读 WiFi 更准）
        try {
            int addr = wm.getConnectionInfo().getIpAddress();
            if (addr != 0) {
                String ip = (addr & 0xff) + "." + ((addr >> 8) & 0xff) + "."
                        + ((addr >> 16) & 0xff) + "." + ((addr >> 24) & 0xff);
                return ip.substring(0, ip.lastIndexOf('.'));
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** 172.16.0.0 ~ 172.31.255.255 才是私网 */
    private static boolean isPrivate172(String ip) {
        try {
            String[] p = ip.split("\\.");
            int n = Integer.parseInt(p[1]);
            return n >= 16 && n <= 31;
        } catch (Exception e) {
            return false;
        }
    }
}
