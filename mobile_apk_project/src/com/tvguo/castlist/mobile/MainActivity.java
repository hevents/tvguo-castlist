package com.tvguo.castlist.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 手机版主界面：同网段自动探测电视果 → 原生播放历史列表。
 * 四个页签：列表（全部投屏历史）/ 收藏 / 搜索 / 关于（仅连接成功后显示）。
 * 搜索页在列表数据里按标题、站点、日期、编号本地过滤，不新增服务端接口；
 * 下拉刷新会重新拉全量列表，回到搜索页时按当前关键词重新过滤。
 * 未连接时只显示「输入 IP / 重新探测」，不显示页签与内容区。
 * 刷新方式为下拉刷新（不依赖 support 库，纯 OnTouch 实现）。
 * 列表与收藏的每条目四个操作：📺 电视播放 / ☆收藏 / ⬇下载到手机 / ✕级联删除（同文件全部记录+文件）。
 * 数据全部来自电视果 TV 版 18090 HTTP API，手机端不直接访问电视果文件系统。
 */
public class MainActivity extends Activity {

    // 页签编号：0=列表 1=收藏 2=搜索 3=关于
    private static final int TAB_LIST = 0;
    private static final int TAB_FAV = 1;
    private static final int TAB_SEARCH = 2;
    private static final int TAB_ABOUT = 3;

    // 版本号只有一个来源：直接读 Manifest 的 versionName（与 TV 版统一为 1.0）。
    // 手机端不再单独升版；以后改版本号只需改 AndroidManifest.xml。
    private String ver() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.0";
        }
    }

    // 下拉刷新触发距离（dp）——build 151 (UI-04): 原为 120px 裸像素（3x 屏只有 40dp，轻拖就误触）
    private static final float PULL_TRIGGER_DP = 64f;

    private TextView status;                  // 顶部连接状态（独占一行）
    private TextView storage;                 // v1.4: 手机剩余空间（状态文字下面独占一行）
    private TextView pullHint;                // 下拉刷新提示条
    private LinearLayout nav;                 // 导航行（页签 / 输入IP / 重新探测）
    private FrameLayout content;              // 内容区（未连接时整体隐藏）
    private ListView listView;                // 列表页：全部投屏历史
    private ListView favListView;             // 收藏页：收藏列表
    private LinearLayout searchView;          // 搜索页：输入框 + 结果列表
    private EditText searchInput;             // 搜索关键词输入框
    private View searchUnderline;             // build 81: 搜索框下划线（与光标分离，避免光标穿线）
    private ListView searchListView;          // 搜索页：结果列表
    private View aboutView;                   // 关于页：静态说明
    private Button tabList, tabFav, tabSearch, tabAbout; // 四个页签按钮（连接后才显示）
    private Button manualBtn, retryBtn;       // 输入IP / 重新探测（未连接时显示）
    private RecordAdapter adapter;            // 历史列表适配器
    private RecordAdapter favAdapter;         // 收藏列表适配器
    private RecordAdapter searchAdapter;      // 搜索结果适配器（复用 RecordAdapter）
    private List<JSONObject> searchRecords = new ArrayList<JSONObject>(); // 搜索结果（同一列表引用）
    private String searchQuery = "";          // 当前搜索词（旋转后恢复）
    private static final String K_SEARCH_QUERY = "rot.searchQuery";
    // build 137: 搜索页「全部 / 已下载 / 未下载」筛选 + 勾选批量删除「没有对应文件的历史条目」
    private static final String K_SEARCH_FILTER = "rot.searchFilter";
    private String searchFilter = "all";
    private final Set<Integer> selectedIds = new HashSet<Integer>();
    private Button filterBtnAll, filterBtnDl, filterBtnNodl, delSelBtn, selAllBtn;
    // build 138: 搜索页空态提示（没有匹配结果时显示，区分「没数据」与「没搜到」）
    private TextView searchEmpty;
    // build 139: 当前结果里可勾选（电视果上没有对应文件）的条目数 ——「全选」按钮的依据
    private int selectableCount = 0;
    // build 151 (UI-02): 单次批量删除上限（与服务端 RecordBatch.MAX_IDS=500 一致）
    private static final int MAX_PICK = 500;
    // build 151 (UI-09): 列表 / 收藏页的空态提示（与搜索页 searchEmpty 对齐）
    private TextView emptyList, emptyFav;
    private TextView aboutText;               // 关于页正文（换主题时一并换色）
    private Theme theme = new Theme();        // 方案 A：TV 主题只读镜像，启动/刷新时查询
    /** A09: 请求代次——每次刷新自增，只有最新代次允许更新界面（防旧请求晚到覆盖新结果） */
    private volatile int dataGen = 0;
    private volatile int favGen = 0;
    private boolean landscape;               // 旋转重建时按当前方向决定顶部 / 条目布局

    private ApiClient api;
    private String tvIp;

    // build 51 (R8): 后台任务线程池提到应用级单例，屏幕旋转重建 Activity 时不再新建池，
    // 在途保存任务不会因旧 Activity 销毁而中断；真正退出时才 shutdown，下次进入由 pool() 重建。
    private static ExecutorService sPool = Executors.newFixedThreadPool(6);
    private static synchronized ExecutorService pool() {
        if (sPool == null || sPool.isShutdown()) sPool = Executors.newFixedThreadPool(6);
        return sPool;
    }
    // build 51 (R8): 在途「保存到手机」的文件名（静态，跨旋转保留）；空 = 无在途保存
    // CR-17: 旧实现是单个 volatile String 槽位，两个并发「下载到手机」会互相覆盖状态提示
    // （下载本身互不影响，只是提示错乱）。改为线程安全的文件名集合。
    // 复审 P1-4: Android 6-9 写公共目录需运行时授权；申请期间暂存待下载文件名
    private static final int REQ_STORAGE = 1001;
    // v4 P2-8: 待保存队列化——Android 6-9 授权对话框出现前连点两个下载，
    // 旧的单槽 String 会让第二个覆盖第一个，授权后只有最后一个开始。
    private static final ConcurrentLinkedQueue<String> sPendingSave =
            new ConcurrentLinkedQueue<String>();
    // v4 P2-8: 改成引用计数——同一文件名两个任务时，先完成的 remove 不会让仍在跑的后一个图标提前消失。
    private static final ConcurrentHashMap<String, AtomicInteger> sSavingFiles =
            new ConcurrentHashMap<String, AtomicInteger>();

    // v5 P2-5: 只读保护提示只弹一次，避免每次下拉刷新都打扰用户
    private static boolean sRoWarned = false;
    private List<JSONObject> records = new ArrayList<JSONObject>();
    private List<JSONObject> favRecords = new ArrayList<JSONObject>();
    // v1.3: 已下载文件 文件名→字节数（既用于判断"已下载"，也用于列表项显示文件体积）
    private Map<String, Long> files = new HashMap<String, Long>();
    // v1.31 P2-3: 完整性未验证（partial）的文件名。/api/files 透出，列表据此把
    // 「播放 / 下载到手机」置灰，避免把长度未知的截断片当完整片播放或转存。
    private Set<String> partialFiles = new HashSet<String>();
    private int currentTab = TAB_LIST;

    // 横竖屏旋转会销毁重建 Activity：这里只保存「看到哪儿了」，数据不缓存、
    // 网络请求照旧。id 优先于 position —— 重建期间电视果若新增/删除记录，
    // 仍能停在原来那条而不是整体偏移一条。
    private static final String K_TAB      = "rot.tab";
    private static final String K_LIST_POS = "rot.list.pos";
    private static final String K_LIST_TOP = "rot.list.top";
    private static final String K_LIST_ID  = "rot.list.id";
    private static final String K_FAV_POS  = "rot.fav.pos";
    private static final String K_FAV_TOP  = "rot.fav.top";
    private static final String K_FAV_ID   = "rot.fav.id";
    // build 81: 搜索页也照列表/收藏保存「看到哪儿了」，横竖屏切换不再回弹到首条
    private static final String K_SEARCH_POS = "rot.search.pos";
    private static final String K_SEARCH_TOP = "rot.search.top";
    private static final String K_SEARCH_ID  = "rot.search.id";

    private int pendingTab = -1;   // -1 = 首次启动，无需恢复
    private int pendingListPos = -1, pendingListTop = 0, pendingListId = -1;
    private int pendingFavPos  = -1, pendingFavTop  = 0, pendingFavId  = -1;
    private int pendingSearchPos = -1, pendingSearchTop = 0, pendingSearchId = -1;

    // 从后台切回前台时刷新用：onCreate 之后的第一次 onResume 不刷新
    //（冷启动 / 旋转重建已由 onCreate → startDiscover() 负责加载）
    private boolean resumedOnce = false;

    // 下拉刷新手势状态
    private float touchStartY = 0f;
    private float touchStartX = 0f;   // build 151 (UI-04): 下拉起点 X（斜向滑动不触发刷新）
    private boolean pulling = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 旋转重建：先读出页签与两个列表的第一条可见位置，等数据回来后再滚回去
        if (savedInstanceState != null) {
            pendingTab      = savedInstanceState.getInt(K_TAB, -1);
            // build 80: 搜索词随旋转恢复；onCreate 末尾写回输入框并重新过滤
            searchQuery     = savedInstanceState.getString(K_SEARCH_QUERY, "");
            // build 137: 搜索页的下载状态筛选随旋转恢复
            searchFilter    = savedInstanceState.getString(K_SEARCH_FILTER, "all");
            pendingListPos  = savedInstanceState.getInt(K_LIST_POS, -1);
            pendingListTop  = savedInstanceState.getInt(K_LIST_TOP, 0);
            pendingListId   = savedInstanceState.getInt(K_LIST_ID, -1);
            pendingFavPos   = savedInstanceState.getInt(K_FAV_POS, -1);
            pendingFavTop   = savedInstanceState.getInt(K_FAV_TOP, 0);
            pendingFavId    = savedInstanceState.getInt(K_FAV_ID, -1);
            // build 81: 搜索页位置随旋转恢复
            pendingSearchPos = savedInstanceState.getInt(K_SEARCH_POS, -1);
            pendingSearchTop = savedInstanceState.getInt(K_SEARCH_TOP, 0);
            pendingSearchId  = savedInstanceState.getInt(K_SEARCH_ID, -1);
        }
        // v1.4: 窗口标题带版本号，方便一眼确认手机装的是哪一版
        setTitle("电视果投屏列表（手机） v" + ver());
        // 旋转会重建 Activity，方向在 onCreate 里确定一次即可（不声明 configChanges）
        landscape = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        // ① 状态文字：竖屏独占一整行（两行文字避免窄屏截断）；
        //    横屏与「剩余空间」并成同一行（各占一半、单行省略），把高度让给列表
        status = new TextView(this);
        status.setTextSize(14);
        status.setTextColor(theme.ink);
        status.setPadding(12, landscape ? 6 : 10, landscape ? 6 : 12, 6);
        if (landscape) {
            status.setSingleLine(true);
            status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }

        // ①b 手机剩余空间：竖屏独占一行，横屏右对齐挤进同一行
        storage = new TextView(this);
        storage.setTextSize(12);
        storage.setTextColor(theme.muted);
        storage.setPadding(landscape ? 6 : 12, landscape ? 6 : 0, 12, 6);
        if (landscape) {
            storage.setSingleLine(true);
            storage.setEllipsize(android.text.TextUtils.TruncateAt.END);
            storage.setGravity(android.view.Gravity.RIGHT | android.view.Gravity.END);
        }

        if (landscape) {
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            topRow.addView(status, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            topRow.addView(storage, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            root.addView(topRow, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        } else {
            root.addView(status, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            root.addView(storage, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        // ② 导航行：四个页签（连接后显示）+ 输入IP / 重新探测（未连接时显示）
        nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setPadding(6, 0, 6, 6);
        tabList = mkTab("列表", TAB_LIST);
        tabFav = mkTab("收藏", TAB_FAV);
        tabSearch = mkTab("搜索", TAB_SEARCH);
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
        nav.addView(tabSearch, navParam());
        nav.addView(tabAbout, navParam());
        nav.addView(manualBtn, navParam());
        nav.addView(retryBtn, navParam());
        root.addView(nav, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ③ 下拉刷新提示条（默认隐藏）
        pullHint = new TextView(this);
        pullHint.setTextSize(13);
        pullHint.setTextColor(theme.accent);
        pullHint.setGravity(android.view.Gravity.CENTER);
        pullHint.setPadding(0, 4, 0, 4);
        pullHint.setVisibility(View.GONE);
        root.addView(pullHint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // ④ 内容区：四个视图叠加，切换时只改可见性
        content = new FrameLayout(this);
        listView = new ListView(this);
        adapter = new RecordAdapter(records, false);
        listView.setAdapter(adapter);
        attachPullRefresh(listView);
        content.addView(listView, fillParam());
        // build 151 (UI-09): 列表页空态（0 条时不再整块空白）
        emptyList = mkEmpty("还没有投屏记录\n从手机向电视果投屏后，片库会自动出现在这里。");
        content.addView(emptyList, fillParam());

        favListView = new ListView(this);
        favAdapter = new RecordAdapter(favRecords, true);
        favListView.setAdapter(favAdapter);
        attachPullRefresh(favListView);
        content.addView(favListView, fillParam());
        // build 151 (UI-09): 收藏页空态
        emptyFav = mkEmpty("还没有收藏\n在列表点「☆ 收藏」，视频会出现在这里且不会被自动清理。");
        content.addView(emptyFav, fillParam());
        // 数据变化（notifyDataSetChanged）时自动同步空态显示
        adapter.registerDataSetObserver(new android.database.DataSetObserver() {
            @Override public void onChanged() { syncEmptyViews(); }
        });
        favAdapter.registerDataSetObserver(new android.database.DataSetObserver() {
            @Override public void onChanged() { syncEmptyViews(); }
        });

        // build 80: 搜索页 = 输入框 + 结果列表，数据从 records 本地过滤，不新增接口
        searchView = new LinearLayout(this);
        searchView.setOrientation(LinearLayout.VERTICAL);
        searchInput = new EditText(this);
        searchInput.setHint("搜索标题 / 站点 / 日期 / #编号");
        searchInput.setSingleLine(true);
        searchInput.setTextSize(15);
        searchInput.setTextColor(theme.ink);
        // build 81: 去掉系统默认背景的下划线——它贴着文字底边，光标会穿过去。
        // 改为输入框透明底 + 独立 2dp 下划线 View，光标完整落在输入区内。
        searchInput.setBackgroundResource(android.R.color.transparent);
        searchInput.setMinHeight(dp(48));
        searchInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        searchView.addView(searchInput, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        searchUnderline = new View(this);
        searchUnderline.setBackgroundColor(theme.accent);
        searchView.addView(searchUnderline, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(2)));
        // build 137: 筛选行（全部 / 已下载 / 未下载）+ 批量删除按钮。
        // 「未下载」= 电视果上**没有对应文件**的历史条目（没下过、或已被空间清理回收）——
        // 这正是用户在管理页里看不见、只能一条条点 ✕ 的那批。
        LinearLayout filterBar = new LinearLayout(this);
        filterBar.setOrientation(LinearLayout.HORIZONTAL);
        filterBar.setPadding(dp(6), dp(4), dp(6), dp(4));
        filterBtnAll = mkChip("全部", new View.OnClickListener() {
            @Override public void onClick(View v) { setSearchFilter("all"); }
        });
        filterBtnDl = mkChip("已下载", new View.OnClickListener() {
            @Override public void onClick(View v) { setSearchFilter("dl"); }
        });
        filterBtnNodl = mkChip("未下载", new View.OnClickListener() {
            @Override public void onClick(View v) { setSearchFilter("nodl"); }
        });
        filterBar.addView(filterBtnAll);
        filterBar.addView(filterBtnDl);
        filterBar.addView(filterBtnNodl);
        // build 139: 筛选行只留三档筛选；「全选 / 删除选中」挪到列表下方的底部操作栏
        searchView.addView(filterBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        paintFilterButtons();
        // build 138: 空态提示 View（筛选行下方、列表上方；无结果时显示并隐藏列表）
        searchEmpty = new TextView(this);
        searchEmpty.setTextSize(14);
        searchEmpty.setTextColor(theme.muted);
        searchEmpty.setPadding(dp(16), dp(18), dp(16), dp(18));
        searchEmpty.setVisibility(View.GONE);
        searchView.addView(searchEmpty, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        searchListView = new ListView(this);
        searchAdapter = new RecordAdapter(searchRecords, false, true); // build 137: 可勾选未下载条目做批量删
        searchListView.setAdapter(searchAdapter);
        attachPullRefresh(searchListView);
        searchView.addView(searchListView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        // build 139: 底部批量操作栏 ——「☐ 全选」+「✕ 删除选中（N）」，固定在列表下方
        LinearLayout bulkBar = new LinearLayout(this);
        bulkBar.setOrientation(LinearLayout.HORIZONTAL);
        bulkBar.setPadding(dp(6), dp(4), dp(6), dp(4));
        selAllBtn = mkChip("☐ 全选", new View.OnClickListener() {
            @Override public void onClick(View v) { selectAll(); }
        });
        delSelBtn = mkChip("✕ 删除选中", new View.OnClickListener() {
            @Override public void onClick(View v) { deleteSelected(); }
        });
        bulkBar.addView(selAllBtn);
        bulkBar.addView(delSelBtn);
        searchView.addView(bulkBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        updateSelCount();
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                searchQuery = s == null ? "" : s.toString();
                applySearchFilter();
            }
        });
        searchInput.setText(searchQuery); // 旋转恢复：写回词并触发一次过滤
        content.addView(searchView, fillParam());

        aboutView = buildAboutView();
        content.addView(aboutView, fillParam());

        root.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        updateStorage();       // v1.4: 首屏就显示剩余空间
        setConnectedUI(false); // 初始未连接：隐藏页签与内容
        // 旋转重建（savedInstanceState != null）优先用静态缓存渲染，避免重新探测 + 重新拉数据
        if (savedInstanceState != null && cachedTvIp != null) {
            final String cachedIp = cachedTvIp;
            tvIp = cachedIp;
            api = new ApiClient(cachedIp);
            setConnectedUI(true);
            // v11-P3-1: 先用缓存立即渲染（避免页签出现、列表空），提示“正在确认连接…”；
            // 后台轻量探活（/api/jobs 短超时），失败再清缓存回退探测。
            renderFromCache();
            status.setText("已连接电视果 " + cachedIp + " · 正在确认连接…");
            pool().execute(new Runnable() {
                @Override public void run() {
                    int st = api.probe();
                    if (st == ApiClient.PROBE_TIMEOUT) { // v13-P3-2: 超时做一次有界重试
                        try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
                        st = api.probe();
                    }
                    final int fstate = st;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (isFinishing() || isDestroyed()) return; // v11: 生命周期守卫
                            if (fstate == ApiClient.PROBE_ALIVE) {
                                updateStatus();
                            } else if (fstate == ApiClient.PROBE_UNREACHABLE) {
                                invalidateCache(); // 明确不可达才清缓存
                                dataGen++; favGen++; // v12-P3-1: 作废 renderFromCache 期间触发的 loadFavs
                                tvIp = null; api = null; setConnectedUI(false);
                                startDiscover();
                            } else {
                                // v13-P3-2: 连续超时仍清缓存回退（有界：探活重试一次后仍超时）
                                invalidateCache();
                                dataGen++; favGen++;
                                tvIp = null; api = null; setConnectedUI(false);
                                startDiscover();
                            }
                        }
                    });
                }
            });
        } else {
            startDiscover();
        }
        // build 51 (R8): 若旋转前有在途保存任务，新 Activity 立即把进度提示恢复出来
        if (!sSavingFiles.isEmpty()) updateStatus();
    }

    /** v12: 旋转缓存渲染——先用缓存立即渲染（避免页签出现、列表空），后台探活确认；恢复滚动位置 */
    private void renderFromCache() {
        records.clear();
        records.addAll(cachedRecords);
        files.clear();
        files.putAll(cachedFiles);
        partialFiles.clear();
        partialFiles.addAll(cachedPartial);
        // build 137: 旋转重建后立刻按当前筛选重算搜索结果（否则新 Activity 的搜索列表是空的，
        // 且「已下载/未下载」筛选要等下一次刷新才对得上缓存里的文件表）
        applySearchFilter();
        if (cachedFavs != null) {
            favRecords.clear();
            favRecords.addAll(cachedFavs);
        }
        if (cachedTheme != null) applyTheme(cachedTheme);
        adapter.notifyDataSetChanged();
        favAdapter.notifyDataSetChanged();
        int tab = pendingTab >= 0 ? pendingTab : TAB_LIST;
        switchTab(tab);
        if (tab == TAB_LIST) {
            restoreListPos(listView, records, pendingListPos, pendingListTop, pendingListId);
            pendingListPos = -1;
        } else if (tab == TAB_SEARCH) {
            restoreListPos(searchListView, searchRecords, pendingSearchPos, pendingSearchTop, pendingSearchId);
            pendingSearchPos = -1;
        } else if (tab == TAB_FAV) {
            // switchTab 已触发 loadFavs（异步），其回调内部会读并恢复 pendingFavPos
        }
        pendingTab = -1; // v13: 消费后复位，避免后续 startDiscover 成功再切回旧页签
        updateStatus();
    }

    /**
     * 从后台切回前台时按当前页签刷新。
     * App 切走再切回不会重建 Activity，onCreate 不会再跑，界面会停在切走那一刻的旧快照；
     * 手机端没有 SSE 订阅，所以这里补一次主动拉取（服务端仍是唯一真相源）。
     *
     * onCreate 之后的第一次 onResume 直接跳过：冷启动与旋转重建已由
     * onCreate → startDiscover() 负责加载，重复拉取没有意义。
     */
    @Override
    protected void onResume() {
        super.onResume();
        if (!resumedOnce) {
            resumedOnce = true;
            return;
        }
        if (api == null || tvIp == null) return; // 未连接：无数据可刷新
        // 记住当前位置，刷新后滚回原来那条（与旋转恢复共用同一套 pending* 字段）
        // 顶端（第 0 条可见）不需要记：刷新后本来就该停在最新一条
        if (currentTab == TAB_LIST) {
            rememberScroll(listView, adapter, false);
            loadData();
        } else if (currentTab == TAB_FAV) {
            rememberScroll(favListView, favAdapter, true);
            loadFavs();
        } else if (currentTab == TAB_SEARCH) {
            // build 81: 搜索页与列表/收藏一样，刷新前记住位置，回来后滚回原来那条
            rememberSearchScroll();
            loadData();
        } else {
            updateStatus(); // 关于页无列表数据，只刷新状态与剩余空间
        }
    }

    /**
     * 刷新前记住「看到哪儿了」，写入 pending* 字段，供 loadData()/loadFavs() 回来后恢复。
     * 顶端（firstVisiblePosition == 0）不记：置 -1 表示无需恢复，刷新后停在最新一条。
     * 非顶端按 id 优先恢复——刷新期间若电视果新增/删除记录，仍停在原来那条而不是整体偏移。
     */
    private void rememberScroll(ListView lv, RecordAdapter ad, boolean fav) {
        int pos = lv.getFirstVisiblePosition();
        View first = lv.getChildAt(0);
        int top = first == null ? 0 : first.getTop();
        int id = -1;
        if (pos > 0 && pos < ad.getCount()) {
            try { id = ((JSONObject) ad.getItem(pos)).optInt("id", -1); }
            catch (Exception ignored) { }
        }
        if (fav) {
            pendingFavPos = pos > 0 ? pos : -1;
            pendingFavTop = top;
            pendingFavId  = id;
        } else {
            pendingListPos = pos > 0 ? pos : -1;
            pendingListTop = top;
            pendingListId  = id;
        }
    }

    /** build 81: 搜索页刷新/切换前记住位置，口径与列表/收藏一致（非顶端按 id 优先恢复） */
    private void rememberSearchScroll() {
        int pos = searchListView.getFirstVisiblePosition();
        View first = searchListView.getChildAt(0);
        int top = first == null ? 0 : first.getTop();
        int id = -1;
        if (pos > 0 && pos < searchAdapter.getCount()) {
            try { id = ((JSONObject) searchAdapter.getItem(pos)).optInt("id", -1); }
            catch (Exception ignored) { }
        }
        pendingSearchPos = pos > 0 ? pos : -1;
        pendingSearchTop = top;
        pendingSearchId  = id;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // build 51 (R8): 旋转重建时 isFinishing()==false，池与在途任务原样保留；
        // 只有用户真正退出才 shutdown()（shutdown 不中断已提交任务，保存不会半途而废）；
        // 下次进入由 pool() 懒重建，避免往已关闭的池提交任务被拒。
        if (isFinishing()) {
            ExecutorService p = sPool;
            if (p != null) p.shutdown();
        }
    }

    /**
     * 配置变更（横竖屏）销毁 Activity 前，只把「看到哪儿了」写进 Bundle。
     * 数据不缓存、不声明 configChanges，探测与四个接口请求照旧重跑；
     * 新 Activity 数据回来后会滚回原位，避免从 #44 跳回最新的 #71。
     */
    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(K_TAB, currentTab);
        out.putString(K_SEARCH_QUERY, searchQuery);
        // build 137: 筛选状态随旋转保存
        out.putString(K_SEARCH_FILTER, searchFilter);
        saveScroll(out, listView, adapter, K_LIST_POS, K_LIST_TOP, K_LIST_ID);
        saveScroll(out, favListView, favAdapter, K_FAV_POS, K_FAV_TOP, K_FAV_ID);
        // build 81: 搜索结果位置也随旋转保存
        saveScroll(out, searchListView, searchAdapter, K_SEARCH_POS, K_SEARCH_TOP, K_SEARCH_ID);
    }

    private void saveScroll(Bundle out, ListView lv, RecordAdapter ad,
                            String kPos, String kTop, String kId) {
        int pos = lv.getFirstVisiblePosition();
        View first = lv.getChildAt(0);
        out.putInt(kPos, pos);
        out.putInt(kTop, first == null ? 0 : first.getTop());
        int id = -1;
        if (pos >= 0 && pos < ad.getCount()) {
            try { id = ((JSONObject) ad.getItem(pos)).optInt("id", -1); }
            catch (Exception ignored) { }
        }
        out.putInt(kId, id);
    }

    /** notifyDataSetChanged() 之后调用；post 一帧确保 ListView 已完成重新测量 */
    private void restoreListPos(final ListView lv, List<JSONObject> data,
                                int pos, final int top, int id) {
        int p = pos;
        if (id >= 0) {
            for (int i = 0; i < data.size(); i++) {
                if (data.get(i).optInt("id", -1) == id) { p = i; break; }
            }
        }
        if (p < 0) return;
        final int target = p;
        lv.post(new Runnable() {
            @Override public void run() { lv.setSelectionFromTop(target, top); }
        });
    }

    /**
     * build 80: 按当前关键词在「列表」全量数据里本地过滤。
     * 匹配字段：#编号、标题、站点、日期、文件名——与 TV 网页端搜索口径一致。
     * 直接复用 records 里的 JSONObject 引用，收藏/下载按钮行为与列表页完全相同。
     */
    private void applySearchFilter() {
        if (searchAdapter == null) return;
        searchRecords.clear();
        String q = SearchFilter.norm(searchQuery);
        for (int i = 0; i < records.size(); i++) {
            JSONObject r = records.get(i);
            // build 137: 叠加「已下载 / 未下载」筛选（按磁盘上有没有对应文件判定）
            if (!searchFilterOk(r)) continue;
            // build 138: 关键词为空 → 文本匹配直接通过（不过滤）；非空才做 contains。
            // 改之前是 build 80 的「必须输入关键词才出结果」——空关键词时整页空白，
            // 连带三个筛选按钮全部失效（手机端与网页端行为不一致的根因）。
            if (!SearchFilter.textOk(SearchFilter.haystack(r, recFileName(r)), q)) continue;
            searchRecords.add(r);
        }
        searchAdapter.notifyDataSetChanged();
        // build 139: 当前结果里可勾选的条目数（「全选」按钮的依据）
        selectableCount = SearchFilter.selectableCount(searchRecords, files.keySet());
        // build 138: 顺带刷新筛选按钮上的实时计数 + 空态提示
        paintFilterButtons();
        updateEmptyState();
        updateSelCount();
    }

    /** build 137: 下载状态筛选——磁盘上有没有对应文件为准（与服务端批量删的口径一致） */
    private boolean searchFilterOk(JSONObject r) {
        if (r == null) return false;
        return SearchFilter.statusOk(searchFilter, files.containsKey(recFileName(r)));
    }

    /** build 137: 切换筛选并重算结果（顺手清掉勾选，避免删到看不见的条目） */
    private void setSearchFilter(String f) {
        searchFilter = f;
        selectedIds.clear();
        applySearchFilter();   // build 138: 内部会刷新按钮高亮与计数
        updateSelCount();
    }

    /** build 137: 筛选按钮的选中态（当前项高亮）；build 138: 顺带刷新按钮上的实时计数 */
    private void paintFilterButtons() {
        // build 138: 计数按当前关键词口径（文本命中里各状态多少条）。
        // 关键词为空时 = 片库全量分布：全部 / 有文件 / 没文件。
        int[] c = SearchFilter.counts(records, files.keySet(), SearchFilter.norm(searchQuery));
        if (filterBtnAll != null) {
            filterBtnAll.setText("全部 " + c[0]);
            filterBtnAll.setTextColor("all".equals(searchFilter) ? theme.accent : theme.muted);
            filterBtnAll.setAlpha("all".equals(searchFilter) ? 1f : 0.6f);
        }
        if (filterBtnDl != null) {
            filterBtnDl.setText("已下载 " + c[1]);
            filterBtnDl.setTextColor("dl".equals(searchFilter) ? theme.accent : theme.muted);
            filterBtnDl.setAlpha("dl".equals(searchFilter) ? 1f : 0.6f);
        }
        if (filterBtnNodl != null) {
            filterBtnNodl.setText("未下载 " + c[2]);
            filterBtnNodl.setTextColor("nodl".equals(searchFilter) ? theme.accent : theme.muted);
            filterBtnNodl.setAlpha("nodl".equals(searchFilter) ? 1f : 0.6f);
        }
    }

    /**
     * build 138: 搜索页空态提示——有结果就隐藏，没结果就说清楚是「没搜到」还是「没数据」。
     * 改之前手机端完全没有空态，一搜不到就一片白，用户分不清原因。
     */
    private void updateEmptyState() {
        if (searchEmpty == null) return;
        boolean empty = searchRecords.isEmpty();
        searchEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (searchListView != null) searchListView.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (!empty) return;
        String q = searchQuery == null ? "" : searchQuery.trim();
        if (q.length() > 0) {
            searchEmpty.setText("没有匹配的记录 —— 换个关键词，或把筛选切到「全部」。");
        } else if (records.isEmpty()) {
            searchEmpty.setText("还没有投屏记录 —— 从手机向电视果投屏后，片库会自动出现在这里。");
        } else {
            searchEmpty.setText("没有符合当前筛选条件的记录。");
        }
    }

    /** build 137: 「删除选中」按钮上的数量与可用状态；build 139: 同时刷新「全选」按钮 */
    private void updateSelCount() {
        int n = selectedIds.size();
        if (delSelBtn != null) {
            delSelBtn.setText(n > 0 ? ("✕ 删除选中（" + n + "）") : "✕ 删除选中");
            delSelBtn.setEnabled(n > 0);
        }
        if (selAllBtn != null) {
            // build 151 (UI-02): 判据与 selectAll() 对齐——单次最多选 min(可选数, MAX_PICK) 条。
            // 原来拿 selectableCount 判：可选 800 条时全选后 n=500 < 800，按钮永远不切「取消全选」。
            int cap = Math.min(selectableCount, MAX_PICK);
            boolean all = cap > 0 && n >= cap;
            selAllBtn.setText(all ? "☑ 取消全选" : "☐ 全选");
            selAllBtn.setEnabled(selectableCount > 0);
        }
    }

    /**
     * build 139: 全选 / 取消全选 —— 只作用于**当前结果里「电视果上没有对应文件」的条目**。
     * 有文件的条目本来就没有勾选框，选中也选不到它们，批量删不会碰到已下载的视频。
     * 单次上限 500（与服务端 RecordBatch 一致），超出时提示分批删除。
     */
    private void selectAll() {
        int[] ids = SearchFilter.selectableIds(searchRecords, files.keySet(), MAX_PICK);
        if (ids.length == 0) {
            toast("当前结果里没有可勾选的记录（已下载的条目不能批量删）");
            return;
        }
        // build 142 (P4-3): 判断「是否已全选」必须用**本次实际能选中的条数** min(可选数, 500)。
        // 原来拿 selectableCount 判：可选 800 条时 selectedIds 最多 500，n>=800 恒假，
        // 按钮永远显示「☐ 全选」，再点只是清空重选同样 500 条，没法一键取消。
        int cap = Math.min(selectableCount, ids.length);
        if (cap > 0 && selectedIds.size() >= cap) {
            selectedIds.clear();   // 已经全选 → 再点一次取消
        } else {
            selectedIds.clear();
            for (int i = 0; i < ids.length; i++) selectedIds.add(ids[i]);
            if (selectableCount > ids.length) {
                toast("一次最多选 " + ids.length + " 条（当前可选 " + selectableCount + " 条），请分批删除");
            }
        }
        if (searchAdapter != null) searchAdapter.notifyDataSetChanged();
        updateSelCount();
    }

    /** build 137: 勾选的记录 id 拼成 ids=1,2,3 */
    private String joinIds() {
        StringBuilder sb = new StringBuilder();
        for (Integer id : selectedIds) {
            if (sb.length() > 0) sb.append(',');
            sb.append(id);
        }
        return sb.toString();
    }

    /** build 81: dp → px，搜索框高度/下划线用固定 dp，不同屏幕密度下光标都不会贴线 */
    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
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
        tabSearch.setVisibility(tabVis);
        tabAbout.setVisibility(tabVis);
        manualBtn.setVisibility(connVis);
        retryBtn.setVisibility(connVis);
        content.setVisibility(connected ? View.VISIBLE : View.GONE);
        pullHint.setVisibility(View.GONE);
        pulling = false;
    }

    /** build 151 (UI-09): 列表 / 收藏页的空态提示 View（居中、次要文字色） */
    private TextView mkEmpty(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(15);
        t.setTextColor(theme.muted);
        t.setGravity(android.view.Gravity.CENTER);
        t.setPadding(dp(24), dp(24), dp(24), dp(24));
        t.setVisibility(View.GONE);
        return t;
    }

    /** build 151 (UI-09): 空态只在当前页签 + 列表为空时显示（不用 ListView.setEmptyView，
     *  它会自行改 ListView 的 visibility，与 switchTab 的叠放式切换打架） */
    private void syncEmptyViews() {
        if (emptyList != null)
            emptyList.setVisibility(currentTab == TAB_LIST && records.isEmpty() ? View.VISIBLE : View.GONE);
        if (emptyFav != null)
            emptyFav.setVisibility(currentTab == TAB_FAV && favRecords.isEmpty() ? View.VISIBLE : View.GONE);
    }

    /** 切换页签：列表 / 收藏 / 搜索 / 关于 */
    private void switchTab(int tab) {
        if (tvIp == null) return; // 未连接时不允许切页签
        currentTab = tab;
        listView.setVisibility(tab == TAB_LIST ? View.VISIBLE : View.GONE);
        favListView.setVisibility(tab == TAB_FAV ? View.VISIBLE : View.GONE);
        searchView.setVisibility(tab == TAB_SEARCH ? View.VISIBLE : View.GONE);
        aboutView.setVisibility(tab == TAB_ABOUT ? View.VISIBLE : View.GONE);
        syncEmptyViews();
        paintTabs();
        // 每次进入收藏页都重新拉取：服务端是收藏数据的唯一真相源，
        // 原来的 favRecords.isEmpty() 判断会让新增收藏在切页时看不到
        if (tab == TAB_FAV && api != null) loadFavs();
        // build 80: 每次进入搜索页按当前词重过滤——列表可能刚被下拉刷新过
        if (tab == TAB_SEARCH) applySearchFilter();
        updateStatus();
    }

    /** 按当前页签与主题重绘四个 tab 的背景 / 文字色（方案 A） */
    private void paintTabs() {
        /* build 151 (UI-19): 页签改用圆角背景 + 水波纹，不再 setBackgroundColor 压成直角纯色块 */
        paintTab(tabList, currentTab == TAB_LIST);
        paintTab(tabFav, currentTab == TAB_FAV);
        paintTab(tabSearch, currentTab == TAB_SEARCH);
        paintTab(tabAbout, currentTab == TAB_ABOUT);
        tabList.setTextColor(currentTab == TAB_LIST  ? theme.accentInk : theme.ink);
        tabFav.setTextColor(currentTab == TAB_FAV   ? theme.accentInk : theme.ink);
        tabSearch.setTextColor(currentTab == TAB_SEARCH ? theme.accentInk : theme.ink);
        tabAbout.setTextColor(currentTab == TAB_ABOUT ? theme.accentInk : theme.ink);
    }

    /** build 151 (UI-19): 单个页签背景——圆角 8dp + 按压水波纹（选中深底用浅波纹，未选中浅底用深波纹） */
    private void paintTab(Button b, boolean on) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(on ? theme.accent : theme.brandLight);
        g.setCornerRadius(dp(8));
        b.setBackground(new RippleDrawable(
                android.content.res.ColorStateList.valueOf(on ? 0x33ffffff : 0x33000000), g, null));
    }

    /** 应用 TV 端主题：只换强调色与文字色，不做全套换肤，保证对比度 */
    private void applyTheme(Theme t) {
        // build 147 (OPT-02): 主题没变（绝大多数下拉刷新/切页签回来都是）只更新引用，
        // 不触发 3 个适配器的全量重绘（RecordAdapter 本来就不复用 convertView，重绘=全量重绑）。
        if (theme != null && theme.sameAs(t)) { theme = t; return; }
        theme = t;
        status.setTextColor(t.ink);
        storage.setTextColor(t.muted);
        pullHint.setTextColor(t.accent);
        if (aboutText != null) aboutText.setTextColor(t.ink);
        // build 153 (F7): 三处空态提示（列表 / 收藏 / 搜索）也跟主题换色 —— 原先只在建 View
        // 时取了一次 theme.muted，applyTheme 漏掉 ⇒ 深色主题下仍是默认 --muted，对比度不足。
        if (emptyList != null) emptyList.setTextColor(t.muted);
        if (emptyFav != null) emptyFav.setTextColor(t.muted);
        if (searchEmpty != null) searchEmpty.setTextColor(t.muted);
        paintTabs();
        adapter.notifyDataSetChanged();   // getView 不复用 convertView，重绘即自动读新色
        favAdapter.notifyDataSetChanged();
        if (searchAdapter != null) searchAdapter.notifyDataSetChanged();
        if (searchInput != null) searchInput.setTextColor(t.ink);
        if (searchUnderline != null) searchUnderline.setBackgroundColor(t.accent); // build 81: 下划线跟随主题色
    }

    /** 启动 / 下拉刷新时查询一次 TV 主题；旧版 TV 或网络异常回退默认色，不阻塞列表 */
    private Theme fetchTheme() {
        return fetchTheme(api);
    }

    /** A09: 传入发起请求时的 ApiClient 快照，避免刷新期间 api 字段被换成新设备 */
    private Theme fetchTheme(ApiClient c) {
        try {
            if (c == null) return new Theme();
            return Theme.from(c.json("/api/theme").optJSONObject("vars"));
        } catch (Exception e) {
            return new Theme();
        }
    }

    /** 关于页：说明本 App 与 TV 版的配合关系 */
    private View buildAboutView() {
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setTextSize(15);
        tv.setTextColor(theme.ink);
        aboutText = tv;
        tv.setLineSpacing(4, 1.15f);
        tv.setPadding(16, 14, 16, 24);
        tv.setText("电视果投屏列表 · 手机版\n\n"
                + "这是手机版 App，需要跟 TV 版配合使用：\n"
                + "1. 电视果上运行 TV 版「投屏列表」APK（提供 18090 服务）；\n"
                + "2. 手机与电视果连接同一个 WiFi；\n"
                + "3. 本 App 启动后自动探测同网段电视果，找到后显示投屏历史。\n\n"
                + "四个页签\n"
                + "· 列表：全部投屏历史，已下载的会显示文件体积，可播放 / 收藏 / 下载到手机 / 删除；\n"
                + "· 搜索：按标题 / 站点 / 日期 / #编号 过滤历史；\n"
                + "· 收藏：已收藏的视频（与 TV 版网页收藏通用）；\n"
                + "· 关于：本说明。\n\n"
                + "刷新与删除\n"
                + "· 列表和收藏页下拉即可刷新；\n"
                + "· 电视果重启 / 换 IP 后下拉刷新会自动重新查找设备；\n"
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

    /** 统一刷新顶部状态文字（竖屏两行显示避免窄屏截断；横屏单行与剩余空间并排） */
    private void updateStatus() {
        updateStorage(); // v1.4: 状态刷新时顺带刷新剩余空间（切页签、下拉刷新都会走到）
        // build 51 (R8): 在途保存优先显示，旋转后用户仍能看到「正在保存」而不是误以为任务丢了
        // CR-17: 支持多个在途任务，列出全部文件名（最多显示 2 个，超出只报数量）
        if (!sSavingFiles.isEmpty()) {
            StringBuilder names = new StringBuilder();
            int n = 0;
            for (String f : sSavingFiles.keySet()) {
                if (n == 2) { names.append(" 等 ").append(sSavingFiles.size()).append(" 个文件"); break; }
                if (n > 0) names.append("、");
                names.append(f);
                n++;
            }
            status.setText("正在保存到手机：" + names
                    + (landscape ? "（旋转不会中断）" : "\n（旋转屏幕不会中断）"));
            return;
        }
        if (tvIp == null) {
            status.setText("未连接电视果：请确认同一 WiFi，或点「输入IP」手动指定");
            return;
        }
        String page;
        if (currentTab == TAB_FAV) page = "收藏 " + favRecords.size() + " 条";
        else if (currentTab == TAB_SEARCH) page = "搜索 " + searchRecords.size() + " 条"; // P3-12: 搜索页状态不再误显示「历史 N 条」
        else if (currentTab == TAB_ABOUT) page = "关于";
        else page = "历史 " + records.size() + " 条";
        // 横屏去掉换行，与右侧「手机剩余空间」保持在同一行
        status.setText("已连接电视果 " + tvIp + (landscape ? " · " : "\n")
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
                                touchStartX = e.getX();
                                pulling = true;
                            }
                        }
                        break;
                    case MotionEvent.ACTION_MOVE:
                        if (pulling) {
                            float dy = e.getY() - touchStartY;
                            float dx = Math.abs(e.getX() - touchStartX);
                            // build 151 (UI-04): 阈值改 dp（不再跟屏幕密度走）；横向位移为主时不触发
                            float th = dp((int) PULL_TRIGGER_DP);
                            if (dy > 0 && dy > dx * 1.5f) {
                                pullHint.setVisibility(View.VISIBLE);
                                pullHint.setText(dy >= th ? "↑ 释放刷新" : "↓ 下拉刷新");
                            }
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (pulling) {
                            float dy = e.getY() - touchStartY;
                            float dx = Math.abs(e.getX() - touchStartX);
                            float th = dp((int) PULL_TRIGGER_DP);
                            pulling = false;
                            if (dy >= th && dy > dx * 1.5f && api != null) {
                                // build 153 (F13): DOWN→UP 之间一次 ACTION_MOVE 都没送达时，
                                // 提示条从没被 setVisibility(VISIBLE) ⇒ 「⟳ 刷新中…」看不见，
                                // 用户完全没有反馈。触发分支补一次置可见（刷新完成后 loadData 会再隐藏）。
                                pullHint.setVisibility(View.VISIBLE);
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

    /** P3-5: 探测在途标记（static——旋转重建会换新 Activity 实例，instance 字段拦不住旧实例的在途探测） */
    private static final java.util.concurrent.atomic.AtomicBoolean discovering =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 旋转缓存：横竖屏转换不重新拉数据（Android 常规做法是保留数据、只重渲染）。
     *  static 字段在旋转（进程未死）时存活；进程被杀后重建时这些为 null，自动回退 startDiscover。 */
    private static String cachedTvIp = null;
    private static List<JSONObject> cachedRecords = null;
    private static Map<String, Long> cachedFiles = null;
    private static Set<String> cachedPartial = null;
    private static List<JSONObject> cachedFavs = null;
    private static Theme cachedTheme = null;

    /** 新-P3-6: 探测/手动连接失败时清空旋转缓存，避免下次旋转把旧设备当"已连接" */
    private static void invalidateCache() {
        cachedTvIp = null; cachedRecords = null; cachedFiles = null;
        cachedPartial = null; cachedFavs = null; cachedTheme = null;
    }

    /** 后台探测电视果 */
    private void startDiscover() {
        if (discovering.get()) return; // P3-5: 探测在途，忽略重复触发（旋转重建 / 连点「重新探测」）
        discovering.set(true);
        status.setText("正在探测同网段的电视果…");
        setConnectedUI(false);
        pool().execute(new Runnable() {
            @Override
            public void run() {
                try {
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
                        if (isFinishing() || isDestroyed()) return; // P3-5: 旧 Activity 已销毁，不再更新其界面
                        if (ip == null) {
                            tvIp = null;
                            api = null;
                            invalidateCache(); // 新-P3-6: 探测失败清空旋转缓存
                            // 复审 P3-12: 递增代次，让失败前已发出的 loadData/loadFavs 回调作废，
                            // 否则晚到的结果会把"未连接"状态的列表重新填满。
                            dataGen++;
                            favGen++;
                            // 探测失败时清掉待恢复状态，避免下次连上后跳到旧位置
                            pendingTab = -1;
                            pendingListPos = -1;
                            pendingFavPos = -1;
                            pendingSearchPos = -1; // build 81: 探测失败不留旧搜索位置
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
                            // 旋转重建后回到原来的页签，而不是强制回列表页
                            int tab = pendingTab >= 0 ? pendingTab : TAB_LIST;
                            pendingTab = -1;
                            switchTab(tab);
                            loadData();
                        }
                    }
                });
                } finally {
                    discovering.set(false);
                }
            }
        });
    }

    /** build 151 (UI-10): 简单 IPv4 校验（四段 0~255，仅 ASCII 数字） */
    private static boolean isIpv4(String s) {
        if (s == null) return false;
        String[] p = s.split("\\.", -1);
        if (p.length != 4) return false;
        for (int i = 0; i < 4; i++) {
            if (p[i].isEmpty() || p[i].length() > 3) return false;
            for (int j = 0; j < p[i].length(); j++) {
                char c = p[i].charAt(j);
                if (c < '0' || c > '9') return false;
            }
            if (Integer.parseInt(p[i]) > 255) return false;
        }
        return true;
    }

    /** 手动输入 IP（探测失败时的兜底） */
    private void askIp() {
        final EditText et = new EditText(this);
        et.setHint("例如 192.168.0.103");
        // build 151 (UI-10): 数字键盘 + 格式校验（空/非法 IPv4 不再发请求，弹窗也不自动关）
        et.setInputType(android.text.InputType.TYPE_CLASS_PHONE);
        et.setSingleLine(true);
        if (tvIp != null) et.setText(tvIp);
        et.setSelection(et.getText().length());
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("手动指定电视果 IP")
                .setView(et)
                .setPositiveButton("连接", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override
            public void onShow(android.content.DialogInterface d) {
                dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        final String ip = et.getText().toString().trim();
                        if (!isIpv4(ip)) {
                            et.setError("请输入正确的 IPv4 地址，例如 192.168.0.103");
                            return;
                        }
                        dlg.dismiss();
                        pool().execute(new Runnable() {
                            @Override
                            public void run() {
                                final boolean ok = probe(ip);
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isFinishing() || isDestroyed()) return; // v12: 生命周期守卫
                                        if (ok) {
                                            invalidateCache(); // v11-P3-2: 手动连接成功也清缓存，避免切设备后旋转显示旧设备
                                            tvIp = ip;
                                            api = new ApiClient(ip);
                                            setConnectedUI(true);
                                            status.setText("已连接电视果 " + ip);
                                            switchTab(TAB_LIST);
                                            loadData();
                                        } else {
                                            invalidateCache(); // 新-P3-6: 手动连接失败也清缓存
                                            toast("无法连接 " + ip + " 的 18090 端口");
                                        }
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });
        dlg.show();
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
        // A09: 每次刷新固定「设备 + 请求代次」。连续刷新或切换 IP 时，
        // 旧请求可能晚到并覆盖新结果——只有最新代次允许更新界面。
        final int gen = ++dataGen;
        final ApiClient c = api;
        pool().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (c == null) return;
                    // 方案 A：TV 是唯一权威，启动 / 下拉刷新时查询一次主题（失败回退默认色）
                    final Theme t = fetchTheme(c);
                    JSONObject listObj = c.json("/api/list");
                    final JSONArray recs = listObj.getJSONArray("records");
                    // v5 P2-5: TV 索引损坏进入只读时提示用户，避免"0 条=数据丢了"的误判
                    final boolean storeWritable = listObj.optBoolean("storeWritable", true);
                    final String storeError = listObj.optString("storeError", "");
                    JSONArray fs = c.array("/api/files");
                    // v1.3: 同时记录文件体积（字节），供列表项「已下载 xx MB」显示
                    final Map<String, Long> fileMap = new HashMap<String, Long>();
                    // v1.31 P2-3: 收集完整性未验证的文件名（服务端 /api/files 的 partial 字段）
                    final Set<String> partialSet = new HashSet<String>();
                    for (int i = 0; i < fs.length(); i++) {
                        JSONObject o = fs.optJSONObject(i);
                        if (o != null) {
                            String name = o.optString("name", "");
                            fileMap.put(name, o.optLong("size", 0));
                            if (o.optBoolean("partial", false)) partialSet.add(name);
                        }
                    }
                    final List<JSONObject> tmp = new ArrayList<JSONObject>();
                    for (int i = recs.length() - 1; i >= 0; i--) {
                        JSONObject o = recs.optJSONObject(i);
                        if (o != null) tmp.add(o);
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != dataGen) {
                                Log.i("CastMobile", "stale list result ignored (gen " + gen
                                        + " < " + dataGen + ")");
                                return;
                            }
                            applyTheme(t);
                            cachedTheme = t; // 旋转缓存主题
                            // clear+addAll 保持同一 List 对象，否则适配器仍持旧引用导致列表空白
                            records.clear();
                            records.addAll(tmp);
                            // build 81: 搜索页旋转重建后滚回原来那条；结果与列表/收藏同口径
                            if (pendingSearchPos >= 0) {
                                restoreListPos(searchListView, searchRecords,
                                        pendingSearchPos, pendingSearchTop, pendingSearchId);
                                pendingSearchPos = -1;
                            }
                            files.clear();
                            files.putAll(fileMap); // 保持同一 Map 对象，适配器 getView 每次读字段
                            partialFiles.clear();
                            partialFiles.addAll(partialSet); // v1.31 P2-3: 同一 Set 引用，保持同步
                            // build 80: 全量列表更新后同步刷新搜索结果（搜索页下拉刷新靠这里）。
                            // build 137: 必须放在 files/partialFiles 更新之后 —— 筛选「已下载/未下载」
                            // 依赖 files（磁盘上有没有对应文件），提前调用会拿上一轮的旧文件表判定。
                            applySearchFilter();
                            // 旋转缓存：供下次旋转直接渲染，不重新拉数据
                            cachedRecords = new ArrayList<JSONObject>(records);
                            cachedFiles = new HashMap<String, Long>(files);
                            cachedPartial = new HashSet<String>(partialFiles);
                            cachedTvIp = tvIp;
                            adapter.notifyDataSetChanged();
                            // 旋转重建后滚回原来那条（只恢复一次，下拉刷新不会跳回旧位置）
                            if (pendingListPos >= 0) {
                                restoreListPos(listView, records,
                                        pendingListPos, pendingListTop, pendingListId);
                                pendingListPos = -1;
                            }
                            pullHint.setVisibility(View.GONE);
                            // v5 P2-5: TV 索引损坏只读时提示一次，避免"0 条=数据丢了"的误判
                            if (!storeWritable && !sRoWarned) {
                                sRoWarned = true;
                                toast("电视果记录文件损坏，已进入只读保护；原文件保留，请先导出备份");
                                if (storeError != null && !storeError.isEmpty())
                                    Log.w("CastMobile", "TV store read-only: " + storeError);
                            } else if (storeWritable) {
                                sRoWarned = false; // 恢复正常后允许下次再提示
                            }
                            updateStatus();
                        }
                    });
                    if (gen != dataGen) return; // 已过期就不再顺带刷收藏
                    loadFavs(); // 顺带刷新收藏数据
                } catch (final Exception e) {
                    // v14: 刷新失败先探活——设备在线属瞬时错误，只提示；
                    // 不可达/超时则自动重新查找设备（电视果重启 / DHCP 换 IP 后无需重开 App）
                    pool().execute(new Runnable() {
                        @Override
                        public void run() {
                            final int st = c == null ? ApiClient.PROBE_UNREACHABLE : c.probe();
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (gen != dataGen) return;
                                    pullHint.setVisibility(View.GONE);
                                    if (st == ApiClient.PROBE_ALIVE) {
                                        toast("加载失败：" + e.getMessage());
                                    } else {
                                        recoverFromRefreshFailure(st == ApiClient.PROBE_TIMEOUT
                                                ? "连接超时" : "设备不可达");
                                    }
                                }
                            });
                        }
                    });
                }
            }
        });
    }

    /** 拉取收藏列表：接口返回按收藏时间倒序，无 favorite 字段，这里补 true */
    private void loadFavs() {
        // A09: 同样固定代次与设备，旧请求结果不得覆盖新结果
        final int gen = ++favGen;
        final ApiClient c = api;
        pool().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (c == null) return;
                    final JSONArray arr = c.array("/api/favorites");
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
                            if (gen != favGen) {
                                Log.i("CastMobile", "stale fav result ignored (gen " + gen
                                        + " < " + favGen + ")");
                                return;
                            }
                            favRecords.clear();
                            favRecords.addAll(tmp);
                            cachedFavs = new ArrayList<JSONObject>(favRecords); // 旋转缓存
                            favAdapter.notifyDataSetChanged();
                            if (pendingFavPos >= 0) {
                                restoreListPos(favListView, favRecords,
                                        pendingFavPos, pendingFavTop, pendingFavId);
                                pendingFavPos = -1;
                            }
                            updateStatus();
                        }
                    });
                } catch (final Exception e) {
                    // v14: 与 loadData 同口径——收藏页下拉刷新失败也先探活再决定是否自动重连
                    pool().execute(new Runnable() {
                        @Override
                        public void run() {
                            final int st = c == null ? ApiClient.PROBE_UNREACHABLE : c.probe();
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (gen != favGen) return;
                                    pullHint.setVisibility(View.GONE);
                                    if (st == ApiClient.PROBE_ALIVE) {
                                        toast("收藏加载失败：" + e.getMessage());
                                    } else {
                                        recoverFromRefreshFailure(st == ApiClient.PROBE_TIMEOUT
                                                ? "连接超时" : "设备不可达");
                                    }
                                }
                            });
                        }
                    });
                }
            }
        });
    }

    // v14: 自动重连——电视果重启 / DHCP 换 IP 后，下拉刷新失败时自动重新查找设备，
    // 不再需要杀掉 App 重开（旧版此时界面停在旧 IP，页签下「重新探测」按钮也不可见）。
    // 15 秒冷却：防止「找到了但服务不稳」时失败→重连→再失败的无限循环。
    private static final java.util.concurrent.atomic.AtomicBoolean recovering =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile long lastRecoveryMs = 0L;

    private void recoverFromRefreshFailure(final String why) {
        final long now = System.currentTimeMillis();
        if (now - lastRecoveryMs < 15000L) {
            // 冷却中：不连环重连，提示用户稍后重试或手动操作
            status.setText("电视果连接失败（" + why + "）· 请稍后下拉重试");
            pullHint.setVisibility(View.GONE);
            return;
        }
        if (!recovering.compareAndSet(false, true)) return; // 已有重连在途
        lastRecoveryMs = now;
        status.setText("电视果连接失败（" + why + "）· 正在重新查找设备…");
        pullHint.setVisibility(View.GONE);
        pool().execute(new Runnable() {
            @Override
            public void run() {
                String ip = null;
                try {
                    ip = TvGuoDiscovery.discover(MainActivity.this, null);
                } catch (Throwable ignored) {
                } finally {
                    final String found = ip;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            recovering.set(false);
                            if (isFinishing() || isDestroyed()) return; // 生命周期守卫
                            if (found != null) {
                                String old = tvIp;
                                invalidateCache(); // 换设备前先清旋转缓存，避免旋转回显旧设备
                                tvIp = found;
                                api = new ApiClient(found);
                                setConnectedUI(true);
                                status.setText("已连接电视果 " + found + " — 加载中…");
                                if (old != null && !old.equals(found)) {
                                    toast("电视果地址已变化：" + old + " → " + found);
                                }
                                switchTab(currentTab);
                                loadData();
                            } else {
                                invalidateCache();
                                dataGen++; favGen++; // 作废在途请求回调
                                tvIp = null;
                                api = null;
                                records.clear();
                                favRecords.clear();
                                files.clear();
                                adapter.notifyDataSetChanged();
                                favAdapter.notifyDataSetChanged();
                                setConnectedUI(false); // 回到未连接界面：露出「重新探测 / 输入IP」
                                updateStatus();
                                toast("未找到电视果：请确认它已开机并与手机同一 WiFi");
                            }
                        }
                    });
                }
            }
        });
    }

    private void toast(final String msg) {
        // v1.4: 统一留日志，便于在没有通知栏 / Toast 不显示的 ROM 上也能验证提示确实触发
        Log.i("CastMobile", "TOAST: " + msg);
        // build 51 (R8): 用主线程 Handler + Application context 出提示——
        // 后台任务在屏幕旋转/Activity 重建后仍能提示，且不持有即将销毁的旧 Activity
        final android.content.Context app = getApplicationContext();
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(app, msg, Toast.LENGTH_SHORT).show();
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

    /**
     * M1: 记录**实际落盘文件名**。同名不同片在电视端会另存为「标题 (2).mp4」，
     * 手机端必须读记录里的 file 字段，否则会去请求一个不存在的旧名字。
     * 旧记录没有 file 字段时回退到标题规则，保证升级后仍能正常播放/下载。
     */
    private static String recFileName(JSONObject r) {
        // build 138: 文件名口径统一收口到 SearchFilter.fileName
        // （筛选判定、计数、勾选、播放、转存全部走同一个函数，不会各算各的）
        return SearchFilter.fileName(r);
    }

    /** 播放：让电视果系统播放器播已下载文件 */
    private void tvPlay(final JSONObject rec) {
        final String fn = recFileName(rec);
        if (!files.containsKey(fn) && !rec.optBoolean("downloaded", false)) {
            toast("该视频还没下载到电视果，请先在网页投屏或点「下载」");
            return;
        }
        // v1.31 P2-3: 完整性未验证的截断片即使列表按钮被绕过也拒绝播放
        if (partialFiles.contains(fn)) {
            toast("该文件完整性未验证，请在网页重试下载后再播放");
            return;
        }
        // CR-11: 与 loadData()/fetchTheme() 一致，提交前固定 ApiClient 快照。
        // 否则后台任务执行时 api 可能已换成新探测到的设备，界面状态却来自旧设备。
        final ApiClient c = api;
        pool().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (c == null) { toast("未连接电视果"); return; }
                    String s = c.get("/api/playontv?name=" + ApiClient.enc(fn));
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
        final ApiClient c = api; // CR-11: 快照
        pool().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (c == null) { toast("未连接电视果"); return; }
                    String s = c.get("/api/favorite?id=" + rec.optInt("id")
                            + "&uuid=" + ApiClient.enc(rec.optString("uuid", ""))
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
                                        List<JSONObject> rm = new ArrayList<JSONObject>();
                                        if (!newOn) {
                                            for (JSONObject r : favRecords) {
                                                if (r.optInt("id") == rec.optInt("id")) rm.add(r);
                                            }
                                            favRecords.removeAll(rm);
                                        }
                                        // 新-P3-6: 同步维护旋转缓存收藏，避免旋转时旧收藏"复活"
                                        if (cachedFavs != null) {
                                            if (newOn) {
                                                boolean found = false;
                                                for (JSONObject r : cachedFavs) {
                                                    if (r.optInt("id") == rec.optInt("id")) { r.put("favorite", true); found = true; break; }
                                                }
                                                // v11-P3-2: 收藏原本不在列表里的记录，补一份进缓存
                                                if (!found) cachedFavs.add(new JSONObject(rec.toString()));
                                            } else {
                                                // v12: 按 id 删（副本 JSONObject 无 equals，removeAll 不可靠）
                                                for (int i = cachedFavs.size() - 1; i >= 0; i--) {
                                                    if (cachedFavs.get(i).optInt("id") == rec.optInt("id")) cachedFavs.remove(i);
                                                }
                                            }
                                        }
                                } catch (Exception ignored) { }
                                adapter.notifyDataSetChanged();
                                favAdapter.notifyDataSetChanged();
                                if (searchAdapter != null) searchAdapter.notifyDataSetChanged(); // 新-P3-2: 搜索页星标同步刷新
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
        final String fn = recFileName(rec);
        if (!files.containsKey(fn) && !rec.optBoolean("downloaded", false)) {
            toast("该视频还没下载到电视果，无法转存到手机");
            return;
        }
        // v1.31 P2-3: 完整性未验证的截断片不转存到手机
        if (partialFiles.contains(fn)) {
            toast("该文件完整性未验证，请在网页重试下载后再转存");
            return;
        }
        // 复审 P1-4: API 23-28 的 WRITE_EXTERNAL_STORAGE 是危险权限，
        // Manifest 声明了但代码从未 requestPermissions → downloadLegacy() 必然 EACCES。
        if (Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            sPendingSave.add(fn); // v4 P2-8: 入队，多次点击都保留
            requestPermissions(
                    new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            return;
        }
        toast("开始下载到手机：" + fn);
        // build 51 (R8): 记录跨旋转的在途保存状态；完成/失败后清除并刷新状态栏
        startSaveToPhone(fn);
    }

    /** 复审 P1-4: Android 6-9 存储权限申请回调——同意则续跑，拒绝则给出明确提示 */
    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_STORAGE) return;
        // v4 P2-8: 依次处理队列里所有待保存文件；未授权时同样要清空队列，避免下次授权重复下载。
        java.util.List<String> pending = new java.util.ArrayList<String>();
        String fn;
        while ((fn = sPendingSave.poll()) != null) pending.add(fn);
        if (pending.isEmpty()) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            for (String p : pending) startSaveToPhone(p);
            toast("已获得存储权限，开始下载 " + pending.size() + " 个文件");
        } else {
            toast("未授权存储权限，无法保存到手机（Android 9 及以下需要）");
        }
    }

    /** 把真正的下载任务投递到线程池（供正常入口与权限回调共用） */
    private void startSaveToPhone(final String fn) {
        // 复审 P3-3(v3): 授权回调期间若已断开连接，api 为 null；原实现直接传给下载线程
        // 抛 NPE 最终提示「下载失败：null」。入口统一拦截，正常入口与权限回调都覆盖。
        if (api == null) {
            toast("连接已断开，请重新发现电视后重试");
            return;
        }
        // v4 P2-8: 引用计数 +1；多次同名下载不会互相提前清状态
        AtomicInteger cnt = sSavingFiles.get(fn);
        if (cnt == null) {
            AtomicInteger fresh = new AtomicInteger(0);
            cnt = sSavingFiles.putIfAbsent(fn, fresh);
            if (cnt == null) cnt = fresh;
        }
        cnt.incrementAndGet();
        updateStatus();
        // v4 P2-8: 快照提到 execute 之前——任务真正执行时 api 可能已被重新探测替换，
        // 原实现在 Runnable 内部才取 api，会用旧设备的文件名打到新设备。
        final ApiClient c = api;
        pool().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (Build.VERSION.SDK_INT >= 29) downloadViaMediaStore(fn, c);
                    else downloadLegacy(fn, c);
                } catch (Exception e) {
                    toast("下载失败：" + e.getMessage());
                } finally {
                    // v4 P2-8: 引用计数 -1，归零才从集合移除
                    AtomicInteger cur = sSavingFiles.get(fn);
                    if (cur != null && cur.decrementAndGet() <= 0) sSavingFiles.remove(fn, cur);
                    runOnUiThread(new Runnable() {
                        @Override public void run() { updateStatus(); }
                    });
                }
            }
        });
    }

    /** Android 10+：用 MediaStore 写公共 Movies，IS_PENDING 防止播放器读到写了一半的文件 */
    private void downloadViaMediaStore(String fn, ApiClient c) throws Exception {
        ContentResolver cr = getContentResolver();
        Uri collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;

        // A08: 只**记录**同名旧条目的 id，绝不打开它写（打开即 "w" 截断，
        // 旧实现一旦下载失败，旧副本就被截成空文件 / 半截文件）。
        // HHZ.3 F1: RELATIVE_PATH 必须**精确匹配**本 App 写入的 "Movies/"，
        // 旧实现用 LIKE 'Movies%'，会把 Movies/子目录 里的同名副本也收进来，
        // 随后被一并删除 —— 清理范围超出实际替换目标。
        List<Long> oldIds = new ArrayList<Long>();
        Cursor cur = cr.query(collection,
                new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
                        + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                new String[]{fn, Environment.DIRECTORY_MOVIES + "/"}, null);
        if (cur != null) {
            while (cur.moveToNext()) oldIds.add(cur.getLong(0));
            cur.close();
        }
        final boolean overwrite = !oldIds.isEmpty();
        if (overwrite) toast("检测到同名文件，校验通过后覆盖：" + fn);

        // A08: 始终写到一个全新的 pending 条目（临时名 fn.new），旧片一个字节都不动
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fn + ".new");
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES);
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(collection, cv);
        if (uri == null) throw new IOException("无法在 Movies 中创建文件");

        final long written;
        OutputStream os = null;
        try {
            os = cr.openOutputStream(uri);
            if (os == null) throw new IOException("无法打开 Movies 输出流");
            // ApiClient.download 现在会在长度不符时抛异常，不会把短读当成功
            written = c.download(fn, os, null);
        } catch (Exception e) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) { }
            throw e; // 旧片保持原样
        } finally {
            if (os != null) try { os.close(); } catch (Exception ignored) { }
        }

        // HHZ.3 F1: 空结果绝不发布（会把有效旧片换成 0 字节文件）
        if (written <= 0) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) { }
            throw new IOException("下载结果为空，已保留原文件");
        }

        // A08: 校验通过才发布——先改名并解除 pending，再删旧条目。
        // 顺序保证任何一步失败旧片都完好（最多留一个 .new 残条目，可手动清理）。
        // HHZ.3 F1: 必须核对 update 影响的行数。旧实现不看返回值，
        // 若 update 返回 0（新条目没改成功、仍是 .new）就继续删旧条目，
        // 结果是旧片被删、新片没发布 —— 两头空。
        try {
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.DISPLAY_NAME, fn);
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            int rows = cr.update(uri, done, null, null);
            if (rows <= 0) {
                throw new IOException("发布新文件失败（update 影响 " + rows + " 行）");
            }
        } catch (Exception e) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) { }
            throw new IOException("发布新文件失败，旧文件已保留：" + e.getMessage());
        }
        int removed = 0;
        for (Long id : oldIds) {
            try {
                if (cr.delete(ContentUris.withAppendedId(collection, id), null, null) > 0) removed++;
            } catch (Exception ignored) { }
        }
        if (overwrite && removed < oldIds.size()) {
            toast("已保存；旧文件未完全清理，请在相册中手动删除");
        }
        finishDownload(fn, written, overwrite);
    }

    /** Android 9 及以下：直接写公共 Movies 文件，再通知媒体扫描登记进媒体库 */
    private void downloadLegacy(String fn, ApiClient c) throws Exception {
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
        if (dir == null) throw new IOException("无法获取 Movies 目录");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建 Movies 目录");
        File out = new File(dir, fn);
        final boolean overwrite = out.exists();
        if (overwrite) toast("检测到同名文件，校验通过后覆盖：" + fn);

        // A08: 先写临时文件，校验通过再原子替换；失败时旧片保持原样
        // HHZ.3 F1: 临时文件名必须**每任务唯一**。旧实现固定用 fn + ".part"，
        // 两个同名任务并发时共用同一暂存路径，会互相覆盖 / 提前发布 / 误清理。
        File part = new File(dir, fn + ".part." + System.currentTimeMillis());
        final long written;
        FileOutputStream fos = new FileOutputStream(part);
        try {
            written = c.download(fn, fos, null);
        } catch (Exception e) {
            // 复审 P3-9(v3): 原实现 catch 与 finally 各 close 一次 fos，第二次抛异常虽被吞掉但多余。
            // 统一由 finally 关闭，这里只负责清理临时文件并抛出。
            try { if (part.exists() && !part.delete()) Log.w("CastMobile", "part cleanup failed"); }
            catch (Exception ignored) { }
            throw e; // 旧片保持原样
        } finally {
            try { fos.close(); } catch (Exception ignored) { }
        }
        // HHZ.3 F1: 空结果绝不发布（会把有效旧片换成 0 字节文件）
        if (written <= 0 || !part.exists() || part.length() <= 0) {
            try { if (part.exists()) part.delete(); } catch (Exception ignored) { }
            throw new IOException("下载结果为空，已保留原文件");
        }
        publishLocal(part, out);
        MediaScannerConnection.scanFile(this,
                new String[]{out.getAbsolutePath()}, new String[]{"video/mp4"}, null);
        finishDownload(fn, written, overwrite);
    }

    /**
     * A08: 本地文件原子替换。先把旧文件挪成 .old，新文件改名失败时恢复旧文件，
     * 绝不允许出现「旧片已删、新片没到位」的空档。
     */
    private static void publishLocal(File tmp, File target) throws IOException {
        if (tmp.renameTo(target)) return;
        File bak = new File(target.getPath() + ".old");
        if (bak.exists() && !bak.delete()) throw new IOException("无法清理残留备份文件");
        boolean movedAside = !target.exists() || target.renameTo(bak);
        if (!movedAside) throw new IOException("无法移开旧文件");
        if (!tmp.renameTo(target)) {
            if (bak.exists() && !bak.renameTo(target)) {
                Log.e("CastMobile", "旧文件恢复失败! " + target.getName());
            }
            throw new IOException("发布新文件失败，旧文件已恢复");
        }
        if (bak.exists() && !bak.delete()) Log.w("CastMobile", "旧文件清理失败 " + bak.getName());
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

    /** 级联删除（P3-3/A4）：先 preview 拿签名 + 条数 → 确认 → 带签名提交；签名不一致服务端 409 */
    private void deleteFull(final JSONObject rec) {
        final String title = rec.optString("title", "视频");
        // CR-11: 快照。deleteFull 最危险——id/uuid 来自旧设备，若请求打到新探测到的设备，
        // 语义就是错的（可能 409，也可能 uuid 恰好匹配的误删）。
        final ApiClient c = api;
        pool().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (c == null) { toast("未连接电视果"); return; }
                    // P3-3/A4: 先拿服务端签名 + 级联条数，避免确认期间集合变化导致误删
                    String pv = c.get("/api/deletepreview?id=" + rec.optInt("id")
                            + "&uuid=" + ApiClient.enc(rec.optString("uuid", "")));
                    final JSONObject p = new JSONObject(pv);
                    if (!p.optBoolean("ok")) {
                        toast(p.optString("msg", "无法确认删除范围"));
                        return;
                    }
                    final int cascade = p.optInt("cascadeCount", 1);
                    final String sig = p.optString("sig", "");
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("删除 " + title)
                                    .setMessage("将删除电视果上的下载文件，以及全部 " + cascade
                                            + " 条指向同一视频的播放历史，不可恢复。确定吗？")
                                    .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface d, int which) {
                                            pool().execute(new Runnable() {
                                                @Override
                                                public void run() {
                                                    try {
                                                        if (c == null) { toast("未连接电视果"); return; }
                                                        // build 50 (R1): 带 uuid；P3-3/A4: 带签名，服务端校验删除范围未变化
                                                        String s = c.get("/api/deletefull?id=" + rec.optInt("id")
                                                                + "&uuid=" + ApiClient.enc(rec.optString("uuid", ""))
                                                                + "&sig=" + ApiClient.enc(sig));
                                                        JSONObject j = new JSONObject(s);
                                                        if (j.optInt("code") == 409) { // 列表已变更，先刷新再让用户重试
                                                            toast(j.optString("msg", "列表已更新，请下拉刷新后重试"));
                                                            loadData();
                                                            return;
                                                        }
                                                        int n = j.optInt("deletedCount", j.optBoolean("recordDeleted") ? 1 : 0);
                                                        String msg = j.optString("msg", "");
                                                        toast(j.optBoolean("ok")
                                                                ? "已删除文件和 " + n + " 条历史"
                                                                : (msg.isEmpty() ? "删除失败" : msg));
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
                    });
                } catch (Exception e) {
                    toast("无法确认删除范围：" + e.getMessage());
                }
            }
        });
    }

    /** build 137: 筛选/批量操作用的轻量按钮（与列表项里的 mkBtn 同风格，但字号略大便于点） */
    private Button mkChip(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12);
        b.setTextColor(theme.accent);
        b.setPadding(dp(10), dp(2), dp(10), dp(2));
        b.setOnClickListener(l);
        return b;
    }

    /**
     * build 137: 批量删除勾选的「没有对应文件」的历史记录。
     * 走服务端新接口 /api/recordbatchpreview（预览 + 签名）→ /api/recordbatch（提交），
     * 与网页端同一套语义：只删历史记录，绝不动已下载的视频文件。
     */
    private void deleteSelected() {
        if (selectedIds.isEmpty()) { toast("请先勾选要删除的记录"); return; }
        final String ids = joinIds();
        final ApiClient c = api;
        pool().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (c == null) { toast("未连接电视果"); return; }
                    String pv = c.get("/api/recordbatchpreview?ids=" + ids);
                    final JSONObject p = new JSONObject(pv);
                    if (!p.optBoolean("ok")) {
                        toast(p.optString("msg", "无法确认删除范围"));
                        return;
                    }
                    final int count = p.optInt("count", 0);
                    final int fav = p.optInt("favCount", 0);
                    final int skip = p.optInt("skipCount", 0);
                    final String sig = p.optString("sig", "");
                    final JSONArray titles = p.optJSONArray("titles");
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) return; // build 141: 生命周期守卫
                            StringBuilder sb = new StringBuilder();
                            if (titles != null) {
                                int n = Math.min(5, titles.length());
                                for (int i = 0; i < n; i++) {
                                    sb.append("· ").append(titles.optString(i, "")).append('\n');
                                }
                                if (titles.length() > 5) sb.append("… 共 ").append(titles.length()).append(" 条\n");
                            }
                            String msg = "确定删除选中的 " + count + " 条历史记录？\n" + sb
                                    + "\n这些记录在电视果上没有对应文件，删除只清理播放历史，不影响已下载的视频。\n删除后不可恢复。";
                            if (fav > 0) msg += "\n⚠️ 其中 " + fav + " 条是收藏记录，删除后收藏也会一并消失。";
                            if (skip > 0) msg += "\n另有 " + skip + " 条已有对应文件，将被跳过。";
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("批量删除历史记录")
                                    .setMessage(msg)
                                    .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface d, int which) {
                                            pool().execute(new Runnable() {
                                                @Override
                                                public void run() {
                                                    try {
                                                        if (c == null) { toast("未连接电视果"); return; }
                                                        String s = c.get("/api/recordbatch?ids=" + ids
                                                                + "&sig=" + ApiClient.enc(sig));
                                                        JSONObject j = new JSONObject(s);
                                                        if (j.optInt("code") == 409) {
                                                            toast(j.optString("msg", "列表已更新，请下拉刷新后重试"));
                                                            // build 142 (P4-3): 409 = 勾选集合已失效，
                                                            // 留着旧勾选再点一次只会重复吃到同一份脏 sig。
                                                            clearSelectionUi();
                                                            loadData();
                                                            return;
                                                        }
                                                        toast(j.optString("msg", "已删除"));
                                                        // build 141: updateSelCount 是直接 setText，
                                                        // 这里是 pool() 工作线程，必须回主线程再改 UI。
                                                        clearSelectionUi();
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
                    });
                } catch (Exception e) {
                    toast("无法确认删除范围：" + e.getMessage());
                }
            }
        });
    }

    /**
     * build 142 (P4-3): 批删成功后 / 409 失效后统一清空勾选。
     * 调用方都在 pool() 工作线程，而 updateSelCount() 是直接 setText，必须回主线程并带生命周期守卫。
     */
    private void clearSelectionUi() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                selectedIds.clear();
                updateSelCount();
            }
        });
    }

    /** 列表适配器：纯代码构建每条目的四个按钮；收藏模式下收藏按钮显示"取消收藏" */
    private class RecordAdapter extends BaseAdapter {
        private final List<JSONObject> data;
        private final boolean favMode;
        // build 137: 搜索页可勾选「电视果上没有对应文件」的条目，批量清理没视频的列表项
        private final boolean selectable;

        RecordAdapter(List<JSONObject> data, boolean favMode) {
            this(data, favMode, false);
        }

        RecordAdapter(List<JSONObject> data, boolean favMode, boolean selectable) {
            this.data = data;
            this.favMode = favMode;
            this.selectable = selectable;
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

            String fn = recFileName(rec);
            Long size = files.get(fn); // 有体积记录即表示电视果上确有该文件
            boolean has = size != null || rec.optBoolean("downloaded", false);
            // v1.31 P2-3: 完整性未验证的文件即使已下载也不可播放 / 转存，避免把截断片当完整片
            boolean partial = partialFiles.contains(fn);
            boolean ready = has && !partial;

            TextView tvTitle = new TextView(MainActivity.this);
            tvTitle.setText("#" + rec.optInt("id") + "  " + rec.optString("title", "(无标题)"));
            tvTitle.setTextSize(15);
            tvTitle.setTextColor(theme.ink);
            // build 137: 搜索页可勾选「电视果上没有对应文件」的条目做批量清理。
            // 已有文件的条目不给勾选框 —— 批量删只动历史记录，绝不牵扯已下载的视频。
            if (selectable && !files.containsKey(fn)) {
                LinearLayout head = new LinearLayout(MainActivity.this);
                head.setOrientation(LinearLayout.HORIZONTAL);
                head.setGravity(android.view.Gravity.CENTER_VERTICAL);
                final CheckBox cb = new CheckBox(MainActivity.this);
                final int rid = rec.optInt("id");
                cb.setChecked(selectedIds.contains(rid));
                cb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(CompoundButton b, boolean checked) {
                        if (checked) selectedIds.add(rid); else selectedIds.remove(rid);
                        updateSelCount();
                    }
                });
                head.addView(cb);
                head.addView(tvTitle, new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                item.addView(head);
            } else {
                item.addView(tvTitle);
            }
            TextView meta = new TextView(MainActivity.this);
            /* build 151 (UI-19): 元信息改成「非空段才拼」——空 site_id / duration 时不再出现「 · 2026-…」这种双分隔符 */
            List<String> parts = new ArrayList<String>();
            String sid = rec.optString("site_id", "");
            if (!sid.isEmpty()) parts.add(sid);
            String rdate = rec.optString("record_date", "");
            if (!rdate.isEmpty()) parts.add(rdate);
            String dur = rec.optString("duration", "");
            if (!dur.isEmpty()) parts.add(dur);
            // v1.3: 「已下载」后追加文件体积，方便在下载到手机前判断文件多大
            String dl = has
                    ? ("已下载" + (size != null && size > 0 ? " " + formatSize(size) : ""))
                    : "未下载";
            parts.add(dl);
            // v1.31 P2-3: 明确提示完整性未验证，解释按钮为何不可用
            if (partial) parts.add("⚠️完整性未验证");
            // M1: 同名不同片被另存时明确标出，不靠通知
            if (rec.optBoolean("conflict", false)) parts.add("⚠️同名另存");
            if (favMode && rec.has("fav_date")) parts.add("收藏于 " + rec.optString("fav_date", ""));
            meta.setText(android.text.TextUtils.join(" · ", parts));
            meta.setTextSize(12);
            meta.setTextColor(theme.muted);

            LinearLayout btns = new LinearLayout(MainActivity.this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            /* build 151 (UI-03): 四个按钮一行等宽（各占 1/4）——原先按系统默认 88dp 最小宽排，
               360dp 窄屏/大字体下最右侧「✕ 删除」会被挤出屏幕。
               build 153 (F1): 「等宽」此前没真生效（容器宽度 WRAP_CONTENT ⇒ weight 不分配），
               已在下面给 btns 确定宽度；按钮本身的 0dp+weight=1f 写法保持不变。 */
            Button playBtn = mkBtn("📺 播放", new View.OnClickListener() {
                @Override
                public void onClick(View v) { tvPlay(rec); }
            });
            btns.addView(playBtn, btnParam());
            final Button favBtn = mkBtn(rec.optBoolean("favorite", false) ? "★ 已收藏" : "☆ 收藏",
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) { toggleFav(rec); }
                    });
            btns.addView(favBtn, btnParam());
            Button downBtn = mkBtn("⬇ 下载", new View.OnClickListener() {
                @Override
                public void onClick(View v) { downloadToPhone(rec); }
            });
            btns.addView(downBtn, btnParam());
            btns.addView(mkBtn("✕ 删除", new View.OnClickListener() {
                @Override
                public void onClick(View v) { deleteFull(rec); }
            }), btnParam());
            // v1.31 P2-3: 没下载或完整性未验证 → 播放 / 下载到手机两按钮置灰且不可点。
            // 收藏 / 删除保持可用（与下载完整性无关）。置灰用 Color.GRAY 覆盖主题主色，
            // setEnabled(false) 让系统不再分发点击，双重保证不可用。
            // P2-4B: 局域网投屏只记录不下载——播放/收藏/下载到手机禁用，仅保留删除，并提示。
            boolean lanOnly = rec.optBoolean("lan_only", false);
            if (lanOnly) {
                playBtn.setEnabled(false);
                favBtn.setEnabled(false);
                downBtn.setEnabled(false);
                playBtn.setTextColor(Color.GRAY);
                favBtn.setTextColor(Color.GRAY);
                downBtn.setTextColor(Color.GRAY);
                meta.setText(meta.getText() + " · ⚠️ 局域网 DLNA 连接 · 只记录不下载");
            } else if (!ready) {
                playBtn.setEnabled(false);
                downBtn.setEnabled(false);
                playBtn.setTextColor(Color.GRAY);
                downBtn.setTextColor(Color.GRAY);
            }

            // 横屏：把标题下方的「元信息」和「四个按钮」并成一行（左信息、右按钮），
            // 减少每条占用的高度；竖屏仍保持原来的上下两行，避免窄屏挤压按钮。
            // 方向已在 onCreate 确定（旋转重建后自动生效），与顶部区域共用同一判断。
            if (landscape) {
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                meta.setSingleLine(true);
                meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.addView(meta, new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                // build 153 (F1): btns 必须拿到「确定的宽度」，0dp+weight=1f 才会真正生效 ——
                // 原先这里是 WRAP_CONTENT ⇒ LinearLayout 按 AT_MOST 量测，四个按钮各按自然宽度排，
                // 「各占 1/4」等于没做（v34 复审 F1）。现在与 meta 各占一半，四个按钮才真的等分。
                row.addView(btns, new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                item.addView(row, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
            } else {
                item.addView(meta);
                // build 153 (F1): 竖屏同样要确定宽度（整张卡片宽）⇒ 四个按钮各占 1/4；
                // 顺带比自然宽度更稳：四按钮总宽恒等于卡片宽，窄屏 / 大字体下不会溢出屏幕。
                item.addView(btns, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
            }
            return item;
        }

        private Button mkBtn(String text, View.OnClickListener l) {
            Button b = new Button(MainActivity.this);
            b.setText(text);
            b.setTextColor(theme.accent);
            b.setTextSize(12);
            // build 151 (UI-03): 一行等宽——清掉默认 88dp 最小宽，内边距改 dp，文案缩成「⬇ 下载」
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setPadding(dp(2), dp(6), dp(2), dp(6));
            b.setOnClickListener(l);
            return b;
        }

        /** build 151 (UI-03): 卡片内四个按钮等分一行。
         *  build 153 (F1): 0dp+weight=1f 只有在父容器宽度「确定」时才会等分，
         *  所以 btns 必须是 MATCH_PARENT（竖屏）或拿到固定份额（横屏）。 */
        private LinearLayout.LayoutParams btnParam() {
            return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        }
    }
}
