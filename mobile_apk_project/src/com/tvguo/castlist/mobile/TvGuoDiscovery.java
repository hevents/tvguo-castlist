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

            if (listener != null) listener.onProgress("SSDP 未找到，扫描本机网段…");
            java.util.List<String> prefixes = localPrefixes(wm);
            if (prefixes.isEmpty()) return null;
            long scanDeadline = System.currentTimeMillis() + 20000; // v11: 总时限 20s
            for (String prefix : prefixes) {
                if (System.currentTimeMillis() > scanDeadline) break;
                String hit = byScan(prefix, listener, scanDeadline);
                if (hit != null) return hit;
            }
            return null;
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
        String lower = text.toLowerCase(java.util.Locale.US); // v12: Locale.US 防土耳其语
        int pos = lower.indexOf("location:");
        if (pos < 0) return null;
        int end = text.indexOf('\n', pos);
        String line = text.substring(pos + 9, end > 0 ? end : text.length()).trim();
        try {
            URL u = new URL(line);
            String host = u.getHost();
            // 只接受内网地址，与 localPrefix 同口径：172.16/12 私网才收
            if (host.startsWith("192.168.") || host.startsWith("10.")
                    || (host.startsWith("172.") && isPrivate172(host))) return host;
        } catch (Exception ignored) {}
        return null;
    }

    /** ② /24 并发扫 18090：先 TCP connect 快筛，再 HTTP 验证；deadline 用于总时限控制 */
    private static String byScan(String prefix, Listener listener, long deadline) {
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
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break; // v12: 单段内也遵守总时限
                String ip = f.get(Math.min(remain, 6000L), TimeUnit.MILLISECONDS);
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
    /** v11-P2-1 + v12-P2-1: 收集物理接口的 /24 前缀（wlan/eth 优先，跳过 VPN/虚拟网卡），
     *  读 InterfaceAddress 前缀长度，/23 及更大补相邻 /24，封顶 4 段 */
    private static java.util.List<String> localPrefixes(WifiManager wm) {
        java.util.List<String> prefixes = new java.util.ArrayList<String>();
        java.util.List<String> phys = new java.util.ArrayList<String>(); // wlan/eth 前缀
        String local24 = ""; // v18 P3-4: 本机所在 /24，排序后置顶，防 cap4 丢本机段
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                String name = ni.getName();
                if (name == null) continue;
                String ln = name.toLowerCase(java.util.Locale.US);
                if (ln.startsWith("tun") || ln.startsWith("ppp") || ln.startsWith("dummy")
                        || ln.startsWith("rmnet") || ln.startsWith("vbox") || ln.startsWith("ipsec")) continue;
                if (ni.isLoopback() || !ni.isUp()) continue;
                boolean physIface = ln.startsWith("wlan") || ln.startsWith("eth");
                // v12-P2-1: 用 getInterfaceAddresses 读子网前缀长度，/23 及更大补相邻 /24
                for (java.net.InterfaceAddress ifa : ni.getInterfaceAddresses()) {
                    java.net.InetAddress a = ifa.getAddress();
                    if (!(a instanceof java.net.Inet4Address) || a.isLoopbackAddress()
                            || a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    // v26 P3-2: 原实现带尾点（"192.168.5."），而 segsFor() 生成的前缀不带尾点（"192.168.5"），
                    // 于是下面 prefixes.contains(local24) 恒为 false —— v18 P3-4 的「本机网段置顶」从未生效：
                    // 排序 + subList(0,4) 封顶后，本机所在 /24 可能被截掉，手机先扫错的 4 个网段，
                    // 企业/校园 Wi-Fi（/21、/16、客户端隔离）下直接表现为「探测不到电视果」。
                    // 与本方法末尾 WifiManager 兜底分支的写法（不带尾点）保持一致。
                    if (local24.isEmpty()) local24 = ip.substring(0, ip.lastIndexOf('.')); // 本机 /24（不带尾点）
                    if (!(ip.startsWith("192.168.") || ip.startsWith("10.")
                            || (ip.startsWith("172.") && isPrivate172(ip)))) continue;
                    short plen = ifa.getNetworkPrefixLength();
                    for (String pfx : segsFor(ip, plen)) {
                        if (!prefixes.contains(pfx)) {
                            prefixes.add(pfx);
                            if (physIface && !phys.contains(pfx)) phys.add(pfx);
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "localPrefixes(NetworkInterface): " + e.getMessage());
        }
        // v11: wlan/eth 物理接口前缀排前
        java.util.Collections.sort(prefixes, new java.util.Comparator<String>() {
            public int compare(String a, String b) {
                boolean pa = phys.contains(a), pb = phys.contains(b);
                if (pa != pb) return pa ? -1 : 1;
                return a.compareTo(b);
            }
        });
        // v18 P3-4: 本机 /24 置顶——排序+cap4 曾把 /21、/16 的本机段丢掉（字典序把 .5 排到后面）
        if (!local24.isEmpty() && prefixes.contains(local24)) {
            prefixes.remove(local24);
            prefixes.add(0, local24);
        }
        // 兜底：仍试一次 WifiManager
        if (prefixes.isEmpty()) {
            try {
                int addr = wm.getConnectionInfo().getIpAddress();
                if (addr != 0) {
                    String ip = (addr & 0xff) + "." + ((addr >> 8) & 0xff) + "."
                            + ((addr >> 16) & 0xff) + "." + ((addr >> 24) & 0xff);
                    prefixes.add(ip.substring(0, ip.lastIndexOf('.')));
                }
            } catch (Exception ignored) {}
        }
        if (prefixes.size() > 4) prefixes = prefixes.subList(0, 4); // 封顶 4 段
        return prefixes;
    }

    /** v13-P3-1: 按子网前缀长度展开 /24 段——本机 /24 优先，其余按距离由近到远（避免 /21+/16+/8 封顶丢本机段） */
    private static java.util.List<String> segsFor(String ip, short plen) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        try {
            String[] p = ip.split("\\.");
            if (p.length != 4) { out.add(ip.substring(0, ip.lastIndexOf('.'))); return out; }
            int c = Integer.parseInt(p[2]);
            int n = plen >= 24 ? 1 : (1 << (24 - plen)); // /23→2, /22→4, /16→256
            if (n < 1) n = 1;
            if (n > 256) n = 256;
            int base = c & ~(n - 1); // 子网起点
            out.add(p[0] + "." + p[1] + "." + c); // 本机 /24 排第一
            for (int d = 1; d < n; d++) {
                int lo = base + d, hi = base + n - 1 - d;
                if (lo < 256) out.add(p[0] + "." + p[1] + "." + lo);
                if (hi != lo && hi < 256) out.add(p[0] + "." + p[1] + "." + hi);
            }
        } catch (Exception e) {}
        if (out.isEmpty()) out.add(ip.substring(0, ip.lastIndexOf('.')));
        return out;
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
