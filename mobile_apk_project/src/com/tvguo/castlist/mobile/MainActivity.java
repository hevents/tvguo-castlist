package com.tvguo.castlist.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;
import android.text.format.Formatter;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 手机版主界面：同网段自动探测电视果 → 原生播放历史列表。
 * 三个页签：列表（全部投屏历史）/ 收藏 / 关于（仅连接成功后显示）。
 * 未连接时只显示「输入 IP / 重新探测」，不显示页签与内容区。
 * 刷新方式为下拉刷新（不依赖 support 库，纯 OnTouch 实现）。
 * 列表与收藏的每条目四个操作：📺 电视播放 / ☆收藏 / ⬇下载到手机 / ✕级联删除（同文件全部记录+文件）。
 * 数据全部来自电视果 TV 版 18090 HTTP API，手机端不直接访问电视果文件系统。
 */
public class MainActivity extends Activity {

    // 页签编号：0=列表 1=收藏 2=关于
    private static final int TAB_LIST = 0;
    private static final int TAB_FAV = 1;
    private static final int TAB_ABOUT = 2;

    // 版本号只有一个来源：直接读 Manifest 的 versionName（与 TV 版统一为 1.0）。
    // 手机端不再单独升版；以后改版本号只需改 AndroidManifest.xml。
    private String ver() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.0";
        }
    }

    // 下拉刷新触发距离（px）
    private static final float PULL_THRESHOLD = 120f;

    private TextView status;                  // 顶部连接状态（独占一行）
    private TextView storage;                 // v1.4: 手机剩余空间（状态文字下面独占一行）
    private TextView pullHint;                // 下拉刷新提示条
    private LinearLayout nav;                 // 导航行（页签 / 输入IP / 重新探测）
    private FrameLayout content;              // 内容区（未连接时整体隐藏）
    private ListView listView;                // 列表页：全部投屏历史
    private ListView favListView;             // 收藏页：收藏列表
    private View aboutView;                   // 关于页：静态说明
    private Button tabList, tabFav, tabAbout; // 三个页签按钮（连接后才显示）
    private Button manualBtn, retryBtn;       // 输入IP / 重新探测（未连接时显示）
    private RecordAdapter adapter;            // 历史列表适配器
    private RecordAdapter favAdapter;         // 收藏列表适配器

    private ApiClient api;
    private String tvIp;
    private final ExecutorService pool = Executors.newFixedThreadPool(6);

    private List<JSONObject> records = new ArrayList<JSONObject>();
    private List<JSONObject> favRecords = new ArrayList<JSONObject>();
    // v1.3: 已下载文件 文件名→字节数（既用于判断"已下载"，也用于列表项显示文件体积）
    private Map<String, Long> files = new HashMap<String, Long>();
    private int currentTab = TAB_LIST;

    // 下拉刷新手势状态
    private float touchStartY = 0f;
    private boolean pulling = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // v1.4: 窗口标题带版本号，方便一眼确认手机装的是哪一版
        setTitle("电视果投屏列表（手机） v" + ver());

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        // ① 状态文字独占一整行
        status = new TextView(this);
        status.setTextSize(14);
        status.setTextColor(0xff444444);
        status.setPadding(12, 10, 12, 6);
        root.addView(status, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ①b v1.4: 手机剩余空间独占一行（放在状态两行下面，字号略小、颜色略浅）
        storage = new TextView(this);
        storage.setTextSize(12);
        storage.setTextColor(0xff888888);
        storage.setPadding(12, 0, 12, 6);
        root.addView(storage, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ② 导航行：三个页签（连接后显示）+ 输入IP / 重新探测（未连接时显示）
        nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setPadding(6, 0, 6, 6);
        tabList = mkTab("列表", TAB_LIST);
        tabFav = mkTab("收藏", TAB_FAV);
        tabAbout = mkTab("关于", TAB_ABOUT);
        manualBtn = new Button(this);
        manualBtn.setText("输入IP");
        manualBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { askIp(); }
        });
        retryBtn = new Button(this);
        retryBtn.setText("重新探测");
        retryBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { startDiscover(); }
        });
        nav.addView(tabList, navParam());
        nav.addView(tabFav, navParam());
        nav.addView(tabAbout, navParam());
        nav.addView(manualBtn, navParam());
        nav.addView(retryBtn, navParam());
        root.addView(nav, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ③ 下拉刷新提示条（默认隐藏）
        pullHint = new TextView(this);
        pullHint.setTextSize(13);
        pullHint.setTextColor(0xff388e3c);
        pullHint.setGravity(android.view.Gravity.CENTER);
        pullHint.setPadding(0, 4, 0, 4);
        pullHint.setVisibility(View.GONE);
        root.addView(pullHint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ④ 内容区：三个视图叠加，切换时只改可见性
        content = new FrameLayout(this);
        listView = new ListView(this);
        adapter = new RecordAdapter(records, false);
        listView.setAdapter(adapter);
        attachPullRefresh(listView);
        content.addView(listView, fillParam());

        favListView = new ListView(this);
        favAdapter = new RecordAdapter(favRecords, true);
        favListView.setAdapter(favAdapter);
        attachPullRefresh(favListView);
        content.addView(favListView, fillParam());

        aboutView = buildAboutView();
        content.addView(aboutView, fillParam());

        root.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        updateStorage();       // v1.4: 首屏就显示剩余空间
        setConnectedUI(false); // 初始未连接：隐藏页签与内容
        startDiscover();
    }

    /** 导航按钮的等分宽度参数 */
    private LinearLayout.LayoutParams navParam() {
        return new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    }

    /** 内容视图铺满参数 */
    private FrameLayout.LayoutParams fillParam() {
        return new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
    }

    /** 创建一个页签按钮 */
    private Button mkTab(String text, final int tab) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { switchTab(tab); }
        });
        return b;
    }

    /**
     * 按连接状态切换 UI：
     * 未连接 → 隐藏三个页签与内容区，只留「输入 IP / 重新探测」；
     * 已连接 → 显示三个页签与内容区，隐藏「输入 IP / 重新探测」。
     */
    private void setConnectedUI(boolean connected) {
        int tabVis = connected ? View.VISIBLE : View.GONE;
        int connVis = connected ? View.GONE : View.VISIBLE;
        tabList.setVisibility(tabVis);
        tabFav.setVisibility(tabVis);
        tabAbout.setVisibility(tabVis);
        manualBtn.setVisibility(connVis);
        retryBtn.setVisibility(connVis);
        content.setVisibility(connected ? View.VISIBLE : View.GONE);
        pullHint.setVisibility(View.GONE);
        pulling = false;
    }

    /** 切换页签：列表 / 收藏 / 关于 */
    private void switchTab(int tab) {
        if (tvIp == null) return; // 未连接时不允许切页签
        currentTab = tab;
        listView.setVisibility(tab == TAB_LIST ? View.VISIBLE : View.GONE);
        favListView.setVisibility(tab == TAB_FAV ? View.VISIBLE : View.GONE);
        aboutView.setVisibility(tab == TAB_ABOUT ? View.VISIBLE : View.GONE);
        tabList.setBackgroundColor(tab == TAB_LIST ? 0xff91c8f0 : 0xffe0e0e0);
        tabFav.setBackgroundColor(tab == TAB_FAV ? 0xff91c8f0 : 0xffe0e0e0);
        tabAbout.setBackgroundColor(tab == TAB_ABOUT ? 0xff91c8f0 : 0xffe0e0e0);
        if (tab == TAB_FAV && api != null && favRecords.isEmpty()) loadFavs();
        updateStatus();
    }

    /** 关于页：说明本 App 与 TV 版的配合关系 */
    private View buildAboutView() {
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setTextSize(15);
        tv.setTextColor(0xff333333);
        tv.setLineSpacing(4, 1.15f);
        tv.setPadding(16, 14, 16, 24);
        tv.setText("电视果投屏列表 · 手机版\n\n"
                + "这是手机版 App，需要跟 TV 版配合使用：\n"
                + "1. 电视果上运行 TV 版「投屏列表」APK（提供 18090 服务）；\n"
                + "2. 手机与电视果连接同一个 WiFi；\n"
                + "3. 本 App 启动后自动探测同网段电视果，找到后显示投屏历史。\n\n"
                + "三个页签\n"
                + "· 列表：全部投屏历史，已下载的会显示文件体积，可播放 / 收藏 / 下载到手机 / 删除；\n"
                + "· 收藏：已收藏的视频（与 TV 版网页收藏通用）；\n"
                + "· 关于：本说明。\n\n"
                + "刷新与删除\n"
                + "· 列表和收藏页下拉即可刷新；\n"
                + "· 删除会删除该视频的下载文件，以及所有指向同一文件的播放历史（不可恢复）。\n\n"
                + "下载到手机\n"
                + "· 视频保存到手机公共「影片 / Movies」目录，可在相册、文件管理器或播放器中直接打开；\n"
                + "· 同名文件直接覆盖，覆盖时会提示；\n"
                + "· 卸载本 App 不会删除已下载的视频。\n\n"
                + "说明\n"
                + "· 数据全部来自电视果播放列表 TV 版，手机端不直接访问电视果文件系统；\n"
                + "· 播放是让电视果的系统播放器播放已下载视频。\n\n"
                + "版本 " + ver() + " · 数据来自电视果播放列表 TV 版");
        sv.addView(tv, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    /** 统一刷新顶部状态文字（两行显示，避免窄屏截断） */
    private void updateStatus() {
        updateStorage(); // v1.4: 状态刷新时顺带刷新剩余空间（切页签、下拉刷新都会走到）
        if (tvIp == null) {
            status.setText("未连接电视果：请确认同一 WiFi，或点「输入IP」手动指定");
            return;
        }
        String page = currentTab == TAB_FAV ? "收藏 " + favRecords.size() + " 条"
                : (currentTab == TAB_ABOUT ? "关于" : "历史 " + records.size() + " 条");
        status.setText("已连接电视果 " + tvIp + "\n"
                + page + " · " + files.size() + " 个已下载文件");
    }

    /**
     * v1.4: 读取手机内置存储的剩余空间 / 总空间，显示在状态文字下面一行。
     * 用 Environment.getExternalStorageDirectory() 拿用户数据分区挂载点做 StatFs；
     * Formatter.formatFileSize 会自动按 KB/MB/GB 选单位并按系统语言本地化。
     */
    private void updateStorage() {
        try {
            StatFs st = new StatFs(Environment.getExternalStorageDirectory().getPath());
            long avail = st.getAvailableBytes();
            long total = st.getTotalBytes();
            storage.setText("手机剩余空间：" + Formatter.formatFileSize(this, avail)
                    + " / 共 " + Formatter.formatFileSize(this, total));
        } catch (Exception e) {
            storage.setText("手机剩余空间：读取失败");
        }
    }

    /**
     * 给 ListView 挂下拉刷新（纯 OnTouch，无 support 库依赖）：
     * 仅当列表在顶部且向下拖拽超过阈值时，松手触发 loadData()。
     */
    private void attachPullRefresh(final ListView lv) {
        lv.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (api == null) return false; // 未连接不响应下拉
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        // 只有在列表顶部（第一条可见且未上滚）才开始记录下拉
                        if (lv.getFirstVisiblePosition() == 0) {
                            View first = lv.getChildAt(0);
                            if (first == null || first.getTop() <= 0) {
                                touchStartY = e.getY();
                                pulling = true;
                            }
                        }
                        break;
                    case MotionEvent.ACTION_MOVE:
                        if (pulling) {
                            float dy = e.getY() - touchStartY;
                            if (dy > 0) {
                                pullHint.setVisibility(View.VISIBLE);
                                pullHint.setText(dy >= PULL_THRESHOLD ? "↑ 释放刷新" : "↓ 下拉刷新");
                            }
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (pulling) {
                            float dy = e.getY() - touchStartY;
                            pulling = false;
                            if (dy >= PULL_THRESHOLD && api != null) {
                                pullHint.setText("⟳ 刷新中…");
                                loadData();
                            } else {
                                pullHint.setVisibility(View.GONE);
                            }
                        }
                        break;
                }
                return false; // 不拦截，ListView 仍可正常滚动和点击按钮
            }
        });
    }

    /** 后台探测电视果 */
    private void startDiscover() {
        status.setText("正在探测同网段的电视果…");
        setConnectedUI(false);
        pool.execute(new Runnable() {
            @Override
            public void run() {
                final String ip = TvGuoDiscovery.discover(MainActivity.this,
                        new TvGuoDiscovery.Listener() {
                            @Override
                            public void onProgress(final String msg) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() { status.setText(msg); }
                                });
                            }
                        });
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (ip == null) {
                            tvIp = null;
                            api = null;
                            records.clear();
                            favRecords.clear();
                            files.clear();
                            adapter.notifyDataSetChanged();
                            favAdapter.notifyDataSetChanged();
                            setConnectedUI(false);
                            updateStatus();
                        } else {
                            tvIp = ip;
                            api = new ApiClient(ip);
                            setConnectedUI(true);
                            status.setText("已连接电视果 " + ip + " — 加载中…");
                            switchTab(TAB_LIST);
                            loadData();
                        }
                    }
                });
            }
        });
    }

    /** 手动输入 IP（探测失败时的兜底） */
    private void askIp() {
        final EditText et = new EditText(this);
        et.setHint("例如 192.168.0.103");
        if (tvIp != null) et.setText(tvIp);
        new AlertDialog.Builder(this)
                .setTitle("手动指定电视果 IP")
                .setView(et)
                .setPositiveButton("连接", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        final String ip = et.getText().toString().trim();
                        pool.execute(new Runnable() {
                            @Override
                            public void run() {
                                final boolean ok = probe(ip);
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (ok) {
                                            tvIp = ip;
                                            api = new ApiClient(ip);
                                            setConnectedUI(true);
                                            status.setText("已连接电视果 " + ip);
                                            switchTab(TAB_LIST);
                                            loadData();
                                        } else {
                                            toast("无法连接 " + ip + " 的 18090 端口");
                                        }
                                    }
                                });
                            }
                        });
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 探测指定 IP 是否是电视果 */
    private boolean probe(String ip) {
        ApiClient c = new ApiClient(ip);
        try {
            return c.json("/api/list").has("records");
        } catch (Exception e) {
            return false;
        }
    }

    /** 拉取播放历史 + 已下载文件名 + 收藏 */
    private void loadData() {
        pool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONArray recs = api.json("/api/list").getJSONArray("records");
                    JSONArray fs = api.array("/api/files");
                    // v1.3: 同时记录文件体积（字节），供列表项「已下载 xx MB」显示
                    final Map<String, Long> fileMap = new HashMap<String, Long>();
                    for (int i = 0; i < fs.length(); i++) {
                        JSONObject o = fs.optJSONObject(i);
                        if (o != null) fileMap.put(o.optString("name", ""), o.optLong("size", 0));
                    }
                    final List<JSONObject> tmp = new ArrayList<JSONObject>();
                    for (int i = recs.length() - 1; i >= 0; i--) {
                        JSONObject o = recs.optJSONObject(i);
                        if (o != null) tmp.add(o);
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            // clear+addAll 保持同一 List 对象，否则适配器仍持旧引用导致列表空白
                            records.clear();
                            records.addAll(tmp);
                            files.clear();
                            files.putAll(fileMap); // 保持同一 Map 对象，适配器 getView 每次读字段
                            adapter.notifyDataSetChanged();
                            pullHint.setVisibility(View.GONE);
                            updateStatus();
                        }
                    });
                    loadFavs(); // 顺带刷新收藏数据
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            pullHint.setVisibility(View.GONE);
                            toast("加载失败：" + e.getMessage());
                        }
                    });
                }
            }
        });
    }

    /** 拉取收藏列表：接口返回按收藏时间倒序，无 favorite 字段，这里补 true */
    private void loadFavs() {
        pool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONArray arr = api.array("/api/favorites");
                    final List<JSONObject> tmp = new ArrayList<JSONObject>();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o != null) {
                            o.put("favorite", true);
                            tmp.add(o);
                        }
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            favRecords.clear();
                            favRecords.addAll(tmp);
                            favAdapter.notifyDataSetChanged();
                            updateStatus();
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() { toast("收藏加载失败：" + e.getMessage()); }
                    });
                }
            }
        });
    }

    private void toast(final String msg) {
        // v1.4: 统一留日志，便于在没有通知栏 / Toast 不显示的 ROM 上也能验证提示确实触发
        Log.i("CastMobile", "TOAST: " + msg);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    /** v1.3: 把字节数格式化成 KB / MB / GB，用 Locale.US 保证小数点恒为 "." */
    private static String formatSize(long bytes) {
        if (bytes <= 0) return "0 B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return Math.round(kb) + " KB";
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        double gb = mb / 1024.0;
        return String.format(Locale.US, "%.2f GB", gb);
    }

    /** 与电视果 WebServer.safeFilename 完全一致，用于反查下载文件名 */
    private static String safeFilename(String s) {
        if (s == null || s.isEmpty()) s = "video";
        String cleaned = s.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        if (cleaned.length() > 80) cleaned = cleaned.substring(0, 80);
        return cleaned;
    }

    /** 播放：让电视果系统播放器播已下载文件 */
    private void tvPlay(final JSONObject rec) {
        final String fn = safeFilename(rec.optString("title", "video")) + ".mp4";
        if (!files.containsKey(fn) && !rec.optBoolean("downloaded", false)) {
            toast("该视频还没下载到电视果，请先在网页投屏或点「下载」");
            return;
        }
        pool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String s = api.get("/api/playontv?name=" + ApiClient.enc(fn));
                    JSONObject j = new JSONObject(s);
                    toast(j.optBoolean("ok") ? "已在电视果播放" : "播放失败：" + j.optString("msg"));
                } catch (Exception e) {
                    toast("播放请求失败：" + e.getMessage());
                }
            }
        });
    }

    /** 收藏 / 取消收藏；收藏页取消后会立即从收藏列表移除 */
    private void toggleFav(final JSONObject rec) {
        final boolean on = !rec.optBoolean("favorite", false);
        pool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String s = api.get("/api/favorite?id=" + rec.optInt("id")
                            + "&on=" + (on ? 1 : 0));
                    JSONObject j = new JSONObject(s);
                    if (j.optBoolean("ok")) {
                        final boolean newOn = on;
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    rec.put("favorite", newOn);
                                    for (JSONObject r : records) {
                                        if (r.optInt("id") == rec.optInt("id")) r.put("favorite", newOn);
                                    }
                                    if (!newOn) {
                                        List<JSONObject> rm = new ArrayList<JSONObject>();
                                        for (JSONObject r : favRecords) {
                                            if (r.optInt("id") == rec.optInt("id")) rm.add(r);
                                        }
                                        favRecords.removeAll(rm);
                                    }
                                } catch (Exception ignored) { }
                                adapter.notifyDataSetChanged();
                                favAdapter.notifyDataSetChanged();
                                updateStatus();
                            }
                        });
                        toast(on ? "已收藏" : "已取消收藏");
                    } else {
                        toast("操作失败");
                    }
                } catch (Exception e) {
                    toast("请求失败：" + e.getMessage());
                }
            }
        });
    }

    /**
     * v1.4: 下载到手机公共「影片 / Movies」目录。
     * Android 10+（API 29+）走 MediaStore：写入即登记进媒体库，相册 / 播放器可直接看到，零权限；
     * Android 9 及以下走 getExternalStoragePublicDirectory + MediaScannerConnection 补扫描。
     * 同名文件一律覆盖，覆盖前 toast 提示；新建条目写失败时会清理残留，避免媒体库留 0 字节垃圾。
     */
    private void downloadToPhone(final JSONObject rec) {
        final String fn = safeFilename(rec.optString("title", "video")) + ".mp4";
        if (!files.containsKey(fn) && !rec.optBoolean("downloaded", false)) {
            toast("该视频还没下载到电视果，无法转存到手机");
            return;
        }
        toast("开始下载到手机：" + fn);
        pool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (Build.VERSION.SDK_INT >= 29) downloadViaMediaStore(fn);
                    else downloadLegacy(fn);
                } catch (Exception e) {
                    toast("下载失败：" + e.getMessage());
                }
            }
        });
    }

    /** Android 10+：用 MediaStore 写公共 Movies，IS_PENDING 防止播放器读到写了一半的文件 */
    private void downloadViaMediaStore(String fn) throws Exception {
        ContentResolver cr = getContentResolver();
        Uri collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;

        // 先按「显示名 + Movies 相对路径」查同名文件，找到就复用它的 Uri 覆盖写入
        Cursor cur = cr.query(collection,
                new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
                        + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                new String[]{fn, Environment.DIRECTORY_MOVIES + "%"}, null);
        long id = -1;
        if (cur != null) {
            if (cur.moveToFirst()) id = cur.getLong(0);
            cur.close();
        }
        final boolean overwrite = id >= 0;
        Uri uri;
        if (overwrite) {
            uri = ContentUris.withAppendedId(collection, id);
            toast("检测到同名文件，将覆盖：" + fn);
        } else {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fn);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES);
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = cr.insert(collection, cv);
            if (uri == null) throw new IOException("无法在 Movies 中创建文件");
        }

        OutputStream os = cr.openOutputStream(uri); // 默认 "w" 模式，覆盖时截断
        if (os == null) throw new IOException("无法打开 Movies 输出流");
        final long written;
        try {
            written = api.download(fn, os, null);
        } catch (Exception e) {
            if (!overwrite) cr.delete(uri, null, null); // 清理新建但写失败的残条目
            throw e;
        } finally {
            try { os.close(); } catch (Exception ignored) { }
        }
        // 写完把 IS_PENDING 置 0 才对相册 / 播放器可见；覆盖时也顺手修正异常残留状态
        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(uri, done, null, null);
        finishDownload(fn, written, overwrite);
    }

    /** Android 9 及以下：直接写公共 Movies 文件，再通知媒体扫描登记进媒体库 */
    private void downloadLegacy(String fn) throws Exception {
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
        if (dir == null) throw new IOException("无法获取 Movies 目录");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建 Movies 目录");
        File out = new File(dir, fn);
        final boolean overwrite = out.exists();
        if (overwrite) toast("检测到同名文件，将覆盖：" + fn);
        FileOutputStream fos = new FileOutputStream(out); // 默认截断，即同名覆盖
        final long written;
        try {
            written = api.download(fn, fos, null);
        } finally {
            fos.close();
        }
        MediaScannerConnection.scanFile(this,
                new String[]{out.getAbsolutePath()}, new String[]{"video/mp4"}, null);
        finishDownload(fn, written, overwrite);
    }

    /** 下载收尾：统一提示 + 刷新顶部剩余空间（写入文件会占用空间） */
    private void finishDownload(final String fn, final long written, final boolean overwrite) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                toast((overwrite ? "已覆盖 " : "已保存到 影片/Movies：")
                        + fn + "（" + formatSize(written) + "）");
                updateStorage();
            }
        });
    }

    /** 级联删除：删文件 + 所有指向同一文件的播放历史（确认框显示将删除的条目数） */
    private void deleteFull(final JSONObject rec) {
        final String title = rec.optString("title", "视频");
        final String fn = safeFilename(rec.optString("title", "video")) + ".mp4";
        // 本地先算同文件的记录条数，给用户明确提示
        int cnt = 0;
        for (JSONObject r : records) {
            if (fn.equals(safeFilename(r.optString("title", "video")) + ".mp4")) cnt++;
        }
        final int count = cnt;
        new AlertDialog.Builder(this)
                .setTitle("删除 " + title)
                .setMessage("将删除电视果上的下载文件，以及全部 " + count
                        + " 条指向同一视频的播放历史，不可恢复。确定吗？")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        pool.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    String s = api.get("/api/deletefull?id=" + rec.optInt("id"));
                                    JSONObject j = new JSONObject(s);
                                    int n = j.optInt("deletedCount", j.optBoolean("recordDeleted") ? 1 : 0);
                                    toast(j.optBoolean("ok")
                                            ? "已删除文件和 " + n + " 条历史" : "删除失败");
                                    loadData();
                                } catch (Exception e) {
                                    toast("请求失败：" + e.getMessage());
                                }
                            }
                        });
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 列表适配器：纯代码构建每条目的四个按钮；收藏模式下收藏按钮显示"取消收藏" */
    private class RecordAdapter extends BaseAdapter {
        private final List<JSONObject> data;
        private final boolean favMode;

        RecordAdapter(List<JSONObject> data, boolean favMode) {
            this.data = data;
            this.favMode = favMode;
        }

        @Override
        public int getCount() { return data.size(); }

        @Override
        public Object getItem(int position) { return data.get(position); }

        @Override
        public long getItemId(int position) { return data.get(position).optInt("id"); }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout item = new LinearLayout(MainActivity.this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setPadding(12, 10, 12, 10);

            final JSONObject rec = data.get(position);

            TextView tvTitle = new TextView(MainActivity.this);
            tvTitle.setText("#" + rec.optInt("id") + "  " + rec.optString("title", "(无标题)"));
            tvTitle.setTextSize(15);
            tvTitle.setTextColor(0xff000000);
            item.addView(tvTitle);

            String fn = safeFilename(rec.optString("title", "video")) + ".mp4";
            Long size = files.get(fn); // 有体积记录即表示电视果上确有该文件
            boolean has = size != null || rec.optBoolean("downloaded", false);
            TextView meta = new TextView(MainActivity.this);
            String extra = favMode && rec.has("fav_date")
                    ? " · 收藏于 " + rec.optString("fav_date", "") : "";
            // v1.3: 「已下载」后追加文件体积，方便在下载到手机前判断文件多大
            String dl = has
                    ? (" · 已下载" + (size != null && size > 0 ? " " + formatSize(size) : ""))
                    : " · 未下载";
            meta.setText(rec.optString("site_id", "") + " · " + rec.optString("record_date", "")
                    + " · " + rec.optString("duration", "") + dl + extra);
            meta.setTextSize(12);
            meta.setTextColor(0xff666666);
            item.addView(meta);

            LinearLayout btns = new LinearLayout(MainActivity.this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            btns.addView(mkBtn("📺 播放", new View.OnClickListener() {
                @Override
                public void onClick(View v) { tvPlay(rec); }
            }));
            btns.addView(mkBtn(rec.optBoolean("favorite", false) ? "★ 已收藏" : "☆ 收藏",
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) { toggleFav(rec); }
                    }));
            btns.addView(mkBtn("⬇ 下载到手机", new View.OnClickListener() {
                @Override
                public void onClick(View v) { downloadToPhone(rec); }
            }));
            btns.addView(mkBtn("✕ 删除", new View.OnClickListener() {
                @Override
                public void onClick(View v) { deleteFull(rec); }
            }));
            item.addView(btns);
            return item;
        }

        private Button mkBtn(String text, View.OnClickListener l) {
            Button b = new Button(MainActivity.this);
            b.setText(text);
            b.setTextSize(11);
            b.setPadding(6, 2, 6, 2);
            b.setOnClickListener(l);
            return b;
        }
    }
}
