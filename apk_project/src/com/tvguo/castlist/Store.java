package com.tvguo.castlist;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.Locale;

/**
 * 投屏记录存储：用 JSON 文件存到 app 私有目录（无需 root、无需存储权限）。
 * 按 video_url 去重；同一 URL 后到的元数据（标题/时长）会补全到已有记录。
 * 该文件可通过 /api/export 导出，也可 adb pull 出来。
 */
public class Store {
    // 单例：WebServer 与 Poller 必须共享同一份内存状态，否则列表看不到新抓的记录
    private static volatile Store instance;

    /** build 162（v37 P2-03）：索引文件长度上限——load() 的只读保护与 save() 的写盘拒绝同一口径，
     *  避免「写得进、下次启动读不回来」的索引（旧实现 save 无上限）。 */
    private static final long MAX_INDEX_BYTES = 16L * 1024 * 1024;

    private final File file;
    private final List<JSONObject> records = new ArrayList<>();
    private final Set<String> seenUrls = new HashSet<>();
    // v18 P3-1: tombstone——刚删过的 URL 短时间内不再重建重下（内存态，不持久化）
    private final Map<String, Long> deletedUrls = new HashMap<>();
    /** v20 P3-1: 最近一次入库/触碰的 URL ≈ 电视当前正在播的片；只给它记 tombstone，
     *  自动清理批量删旧记录时不再把所有 URL 写进 map。 */
    private String lastIngestedUrl = "";
    private int nextId = 1;
    /** v42: 数据版本号，每次落盘成功后自增。SSE 指纹用它做 O(1) 变更检测，
     *  取代旧的"每秒全量序列化 400+ 记录"。 */
    private volatile long rev = 0;
    /** build 50 (R3): 磁盘文件损坏时置 false，保留损坏原件不覆盖，避免二次数据丢失 */
    private volatile boolean writable = true;
    /** A04: 最近一次 save() 是否真正落盘成功。
     *  v5 P2-5: 现由 /api/list 输出 storeWritable/storeError 供前端只读提示使用；
     *  业务写入判定仍一律用 save() 返回值 + lastAddFailed()，不要据本字段写新逻辑。 */
    private volatile boolean lastSaveOk = true;
    /** v5 P2-5: 坏文件只读保护的原因摘要，供 /api/list 传给前端显示，便于远程排查 */
    private volatile String loadError = "";
    /** build 169（v38 P2-03）：load() 是否失败（超限/损坏）——区别于「正常空库」与「load 成功但 save 被拒」。 */
    private volatile boolean loadFailed = false;
    /** build 169（v38 P2-03）：失败类别："too_large" / "corrupt" / "save_rejected" / ""。 */
    private volatile String failKind = "";
    /** build 169（v38 P2-03）：save() 因超 16MB 上限被拒绝（内存已载入、磁盘旧索引可读）。 */
    private volatile boolean saveRejected = false;
    /** v26 P4-4: all() 的深拷贝快照缓存（按 rev 判定）。
     *  原实现每次都「全量序列化 + 全量重新解析」——561 条记录时 /api/list 平均近 500ms、
     *  主页渲染更慢，而同一次数据变更会被多个调用方反复索要同一份快照。 */
    private JSONArray allCache = null;
    private long allCacheRev = -1;

    public long revision() { return rev; }

    /** v5 P2-5: 供 /api/list 输出只读状态（业务写入判定请用 save() 返回值） */
    public boolean lastSaveOk() { return lastSaveOk; }
    /** v5 P2-5: 索引文件是否可写（损坏时 false） */
    public boolean isWritable() { return writable; }
    /** v5 P2-5: 只读原因摘要（正常为空串） */
    public String getLoadError() { return loadError; }
    /** build 169（v38 P2-03）：load() 失败（超过 16MB 或损坏）——不是空片库。 */
    public boolean isLoadFailed() { return loadFailed; }
    /** build 169（v38 P2-03）：失败类别 "too_large" / "corrupt" / "save_rejected" / ""。 */
    public String getFailKind() { return failKind; }
    /** build 169（v38 P2-03）：save() 因超过 16MB 上限被拒绝（原索引仍在磁盘且可读）。 */
    public boolean isSaveRejected() { return saveRejected; }
    /** build 169（v38 P2-03）：索引文件路径（只读下载原件 / 页面横幅展示）。 */
    public File indexFilePath() { return file; }

    /** HHZ.3 S1: 最近一次 add() 是否因**写盘失败**而回滚。
     *  add() 返回 false 有两种含义：① URL 已存在（正常，无需重试）；② 落盘失败已回滚（必须重试）。
     *  调用方（Poller）必须据此区分，否则会把「写盘失败」当成「已处理」，
     *  提前更新去重状态导致这条投屏永远不再入库（实测移除障碍后轮询六次仍零记录）。 */
    private volatile boolean lastAddFailed = false;
    public boolean lastAddFailed() { return lastAddFailed; }

    // v16: 设置项持久化（SharedPreferences，应用私有，重启/重装覆盖安装都保留）
    private static final String PREFS_NAME = "castlist_settings";
    private static final String KEY_RESUME_ON_BOOT = "resume_on_boot";
    private final SharedPreferences prefs;

    public static synchronized Store getInstance(Context ctx) {
        if (instance == null) instance = new Store(ctx.getApplicationContext());
        return instance;
    }

    private Store(Context ctx) {
        file = new File(ctx.getFilesDir(), "cast_playlist.json");
        prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        // v7 P2-1: 只加耗时打点，不改启动时序（load 仍同步，真机 records 250+ 冷启动未见 ANR）。
        // 日志供后续判断是否需要把 load() 移后台，避免为未证实的收益改启动状态机。
        long t0 = System.currentTimeMillis();
        load();
        Log.i("CastList", "Store.load() cost " + (System.currentTimeMillis() - t0)
                + "ms, records=" + records.size() + ", writable=" + writable);
    }

    /**
     * v16: 开机是否自动重播上次视频（默认 true = 保持原有行为）。
     * 用 SharedPreferences 而非塞进 cast_playlist.json，避免污染 /api/export 的记录数组结构。
     */
    public synchronized boolean isResumeOnBoot() {
        return prefs.getBoolean(KEY_RESUME_ON_BOOT, true);
    }

    /** v16: 网页开关写入设置；commit() 同步落盘，确保紧接着断电/重启也能读到 */
    public synchronized void setResumeOnBoot(boolean on) {
        prefs.edit().putBoolean(KEY_RESUME_ON_BOOT, on).commit();
        Log.i("CastList", "setting resume_on_boot = " + on);
    }

    /**
     * HHZ.3 S3: 找出顶层 JSON 数组的结束下标（+1），字符串字面量内的括号不计数。
     * 用于检测「首个数组之后还有多余内容」——org.json 会静默忽略尾随数据。
     * @return 顶层数组结束后的下标；结构不完整返回 -1
     */
    private static int topLevelArrayEnd(String s) {
        int depth = 0;
        boolean inStr = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') { inStr = true; continue; }
            if (c == '[' || c == '{') depth++;
            else if (c == ']' || c == '}') {
                depth--;
                if (depth == 0) return i + 1;
                if (depth < 0) return -1;
            }
        }
        return -1;
    }

    /** 从磁盘加载已有记录 */
    private synchronized void load() {
        if (!file.exists()) return;
        // P3-6: 索引文件异常膨胀（>16MB）进入只读保护并保留原件，避免 OOM / 长时间阻塞主线程
        if (file.length() > MAX_INDEX_BYTES) {
            writable = false;
            loadFailed = true;
            failKind = "too_large";
            loadError = "索引文件超过 16MB，已进入只读保护（原件保留：" + file.getAbsolutePath() + "）";
            Log.e("CastList", "Store load: file too large (" + file.length() + " bytes), read-only mode");
            return;
        }
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            if (sb.length() == 0) return;
            String text = sb.toString();
            // HHZ.3 S3: 必须确认整个文件**只有一个**顶层数组。
            // 旧实现直接 new JSONArray(text)，org.json 会解析首个数组后忽略尾随内容：
            // 实测「[] [...]」被当成空数组且不报错，下次 add 成功就把后半段覆盖丢失。
            int endIdx = topLevelArrayEnd(text);
            if (endIdx < 0 || !text.substring(endIdx).trim().isEmpty()) {
                throw new JSONException("索引文件含多余内容（尾随数据），拒绝加载");
            }
            JSONArray arr = new JSONArray(text);
            // build 50 (R3): 先全部解析到临时容器，成功后再一次性提交到内存。
            // 坏文件（半截 JSON / 结构异常）时不污染已有状态，也绝不覆盖原件。
            List<JSONObject> loaded = new ArrayList<JSONObject>();
            Set<String> urls = new HashSet<String>();
            // HHZ.3 S3: id / uuid 必须唯一。旧实现只取 maxId，
            // 同 id 的两条记录会被一次 deleteIds 一起删掉（实测：删 id=4 移除两条不同记录）。
            Set<Integer> ids = new HashSet<Integer>();
            Set<String> uuids = new HashSet<String>();
            int maxId = 0;
            boolean uuidMigrated = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                // build 50 (R1): 旧记录没有 uuid，加载时补齐一个不可复用标识并立即落盘固化，
                // 否则重启会换一个 uuid、手机缓存的旧值会误触发 409。旧数据格式平滑迁移。
                String uuid = o.optString("uuid", "");
                if (uuid.isEmpty()) {
                    try { o.put("uuid", UUID.randomUUID().toString()); uuidMigrated = true; }
                    catch (Exception ignored) {}
                    uuid = o.optString("uuid", "");
                }
                if (!uuid.isEmpty() && !uuids.add(uuid)) {
                    throw new JSONException("索引文件 uuid 重复: " + uuid);
                }
                loaded.add(o);
                urls.add(o.optString("video_url", ""));
                int id = o.optInt("id", 0);
                if (id <= 0 || !ids.add(id)) {
                    throw new JSONException("索引文件 id 非法或重复: " + id);
                }
                if (id >= maxId) maxId = id;
            }
            records.addAll(loaded);
            seenUrls.addAll(urls);
            nextId = maxId + 1;
            if (uuidMigrated) {
                // A6: 迁移固化写盘失败必须显式进入只读——否则下次启动会重新分配 uuid，
                // 手机缓存的旧 uuid 会误触发 409（删除链路假性失效）。保留损坏/未固化原件。
                if (!save()) {
                    writable = false;
                    loadError = "uuid 迁移固化失败，已进入只读保护（原件保留）";
                    Log.e("CastList", "uuid migration persist failed, read-only mode");
                }
            }
            Log.i("CastList", "Store loaded " + records.size() + " records");
        } catch (Exception e) {
            // build 50 (R3): 坏文件保护——置只读，保留损坏原件供人工恢复，
            // 后续 save() 一律拒绝写入，避免把损坏内容当作最新状态覆盖回去。
            writable = false;
            loadFailed = true;
            failKind = "corrupt";
            // v5 P2-5: 记录错误摘要供前端显示（原文件保留不覆盖）
            // build 162（v37 P2-03）：摘要里带上原件保留路径，方便远程排查（原文件绝不覆盖）
            loadError = (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                    + "（原件保留：" + file.getAbsolutePath() + "）";
            Log.e("CastList", "Store load error (read-only mode): " + e.getMessage());
        } finally {
            if (r != null) try { r.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * 原子写入磁盘（临时文件 → fsync → rename → 成功后才更新内存 rev）。
     * A04: 返回是否真正落盘成功——调用方必须在 false 时回滚内存快照，
     * 否则会出现「接口返回成功、重启后改动消失」的假成功。
     */
    private boolean save() {
        if (!writable) { // build 50 (R3): 坏文件只读保护，绝不覆盖损坏原件
            Log.e("CastList", "Store save skipped: read-only mode (corrupt file preserved)");
            lastSaveOk = false;
            return false;
        }
        // v26 P4-4: 落盘打点——排查「清理一次删 N 个文件要写几次盘」时用
        // （改前清理 20 个文件 = 20 次全量写盘，改后 = 1 次）。
        Log.d("CastList", "Store.save() records=" + records.size());
        File tmp = new File(file.getPath() + ".tmp");
        FileOutputStream fos = null;
        boolean ok = false;
        try {
            // A04: 先完整序列化到内存字符串。任一元素异常时直接失败，绝不写出半截内容。
            String json = new JSONArray(records).toString();
            byte[] data = json.getBytes("UTF-8");
            // build 162（v37 P2-03）：与 load() 同一 16MB 上限——超限拒绝写盘并进入只读保护，
            // 绝不写出「下次启动 load 读不回来」的索引（旧实现能写不能读：重启即整份只读）。
            if (data.length > MAX_INDEX_BYTES) {
                writable = false;
                saveRejected = true;
                failKind = "save_rejected";
                loadError = "索引文件将超过 16MB 上限，已拒绝写盘并进入只读保护（原件保留："
                        + file.getAbsolutePath() + "）";
                Log.e("CastList", "Store save refused: serialized " + data.length
                        + " bytes > " + MAX_INDEX_BYTES + " bytes limit (read-only mode)");
                ok = false;
            } else {
                fos = new FileOutputStream(tmp);
                fos.write(data);
                fos.flush();
                fos.getFD().sync(); // build 50 (R3): fsync 确保 rename 前数据真正落盘
                fos.close();
                fos = null;
                ok = tmp.renameTo(file);
                if (ok) {
                    rev++; // v42: 仅在真正落盘成功后递增版本号（R3 的 revision() 判定依赖此信号）
                } else {
                    Log.e("CastList", "Store save: renameTo failed");
                }
            }
        } catch (Exception e) {
            ok = false;
            Log.e("CastList", "Store save error: " + e.getMessage());
        } finally {
            if (fos != null) try { fos.close(); } catch (Exception ignored) {}
        }
        if (!ok) {
            try { if (tmp.exists() && !tmp.delete()) Log.w("CastList", "tmp cleanup failed"); }
            catch (Exception ignored) {}
            Log.e("CastList", "Store save FAILED — 数据未落盘，请勿断电");
        }
        lastSaveOk = ok;
        return ok;
    }

    /**
     * 新增一条记录（去重）。
     * @return true=新增成功；false=重复或无效
     */
    public synchronized boolean add(JSONObject info) {
        return add(info, true);
    }

    /**
     * build 170（v38 P2-05）：新增一条记录（去重），重复 URL 可选择不 touch。
     * @param touchExisting 重复 URL 时是否更新时间戳并置顶；false 时只补全缺失元数据
     * @return true=新增成功；false=重复或无效
     */
    public synchronized boolean add(JSONObject info, boolean touchExisting) {
        String url = info.optString("video_url", "");
        if (url.startsWith("http")) lastIngestedUrl = url; // v20 P3-1: 当前正在播的 URL
        if (!url.startsWith("http") || seenUrls.contains(url)) {
            // 重复项：不重复下载。真正重复投屏（touchExisting=true）才更新时间戳并置顶；
            // 同会话静默补全元数据（touchExisting=false）只补缺失字段，不改 record_date 与顺序。
            boolean fillFailed = false;
            if (seenUrls.contains(url)) {
                fillMissing(url, info);
                fillFailed = this.fillFailed;
                if (touchExisting) touch(url, info);
            }
            // 补全落盘失败（A04 已回滚）→ 通知调用方重试；正常重复仍保持 false（HHZ.3 S1）
            lastAddFailed = fillFailed;
            return false;
        }
        seenUrls.add(url);
        try {
            info.put("id", nextId);
            // build 50 (R1): 不可复用标识——删除时校验它，杜绝「旧 id 指向新片」误删。
            // UUID 与自增 id 无关，删掉最大 id 记录后即便 nextId 回退，也不会撞车。
            info.put("uuid", UUID.randomUUID().toString());
        } catch (Exception e) { seenUrls.remove(url); lastAddFailed = true; return false; }
        nextId++;
        records.add(info);
        // A04: 落盘失败必须回滚内存，否则「返回成功」但重启后这条记录消失。
        if (!save()) {
            records.remove(records.size() - 1);
            seenUrls.remove(url);
            nextId--;
            lastAddFailed = true; // HHZ.3 S1: 通知调用方必须重试
            Log.e("CastList", "add rolled back: 落盘失败，记录未保存 #" + info.optInt("id"));
            return false;
        }
        lastAddFailed = false;
        Log.i("CastList", "NEW #" + info.optInt("id") + " " + info.optString("title"));
        return true;
    }

    /**
     * 重复投屏：更新该记录的投屏时间为当前时间，并移到列表末尾（WebServer 倒序显示 = 置顶）。
     * 不新增记录、不触发重复下载；仅给用户一个"刚刚投过"的可见反馈。
     */
    private void touch(String url, JSONObject info) {
        boolean changed = false;
        for (int i = 0; i < records.size(); i++) {
            JSONObject o = records.get(i);
            if (!url.equals(o.optString("video_url", ""))) continue;
            String oldDate = o.optString("record_date", "");
            try {
                // 用 info 里 Poller 传来的当前时间更新时间戳
                String now = info.optString("record_date", "");
                if (!now.isEmpty()) { o.put("record_date", now); changed = true; }
                // 移到末尾：列表页是倒序遍历的，末尾 = 显示在最上面
                records.remove(i);
                records.add(o);
                changed = true;
                Log.i("CastList", "TOUCH #" + o.optInt("id") + " " + o.optString("title")
                        + " -> " + now);
            } catch (Exception e) { Log.w("CastList", "touch: " + e.getMessage()); }
            // A04: 落盘失败回滚（恢复原时间戳与原位置），避免内存与磁盘不一致
            if (changed && !save()) {
                records.remove(records.size() - 1);
                records.add(i, o);
                try { o.put("record_date", oldDate); } catch (Exception ignored) {}
                Log.e("CastList", "touch rolled back: 落盘失败 #" + o.optInt("id"));
            }
            break;
        }
    }

    /** 最近一次 fillMissing 是否落盘失败（add 据此置 lastAddFailed）。 */
    private boolean fillFailed = false;

    /** 补全已有记录缺失的标题/时长/封面。
     *  build 170（v38 P2-05）：返回是否实际写入且 save() 成功；false 可能是无改动或落盘失败（失败已回滚并置 fillFailed）。 */
    private boolean fillMissing(String url, JSONObject info) {
        fillFailed = false;
        boolean changed = false;
        JSONObject hit = null;
        List<String> changedKeys = new ArrayList<String>();
        List<String> oldVals = new ArrayList<String>();
        for (JSONObject o : records) {
            if (url.equals(o.optString("video_url", ""))) {
                hit = o;
                String[] keys = {"title", "duration", "image_url"};
                for (String k : keys) {
                    String old = o.optString(k, "");
                    String nu = info.optString(k, "");
                    // A5: 占位标题「(无标题)」同样可被真实标题替换——否则首轮元数据没拿到时，
                    // 后续再拿到真实标题也不更新，列表永久显示「(无标题)」。file 字段不动。
                    boolean placeholder = "title".equals(k) && "(无标题)".equals(old);
                    boolean replaceable = old.isEmpty() || "null".equals(old) || placeholder;
                    if (replaceable && !nu.isEmpty() && !"null".equals(nu)
                            && !(placeholder && "(无标题)".equals(nu))) {
                        try {
                            o.put(k, nu);
                            changedKeys.add(k);
                            oldVals.add(old);
                            changed = true;
                        } catch (Exception ignored) {}
                    }
                }
                // 站点修正：入库时 detectSite 未识别 bilibili 域名而落 "other" 的记录，
                // 重新投屏（fillMissing 被 touch 调用）时按直链补全为 bilibili。
                String oldSite = o.optString("site_id", "");
                if ("other".equals(oldSite) || oldSite.isEmpty()) {
                    String lu = url.toLowerCase();
                    if (lu.contains("bilibili") || lu.contains("bilivideo") || lu.contains("biliapi")) {
                        try {
                            o.put("site_id", "bilibili");
                            changedKeys.add("site_id");
                            oldVals.add(oldSite);
                            changed = true;
                        } catch (Exception ignored) {}
                    }
                }
                break;
            }
        }
        // A04: 落盘失败回滚补全的字段
        if (changed && !save()) {
            if (hit != null) {
                for (int i = 0; i < changedKeys.size(); i++) {
                    try { hit.put(changedKeys.get(i), oldVals.get(i)); } catch (Exception ignored) {}
                }
            }
            fillFailed = true;
            Log.e("CastList", "fillMissing rolled back: 落盘失败 " + url);
            return false;
        }
        return changed;
    }

    /**
     * HH:MM:SS → 秒（兼容 UPnP TrackDuration 的可选小数秒，如 00:00:00.000 / 00:09:31.500）。
     * build 145（v31 P4-1/P4-3）：long 计算防 int 溢出；分、秒必须 &lt; 60；总秒数超 Integer.MAX_VALUE 拒绝；
     * 非法 / 越界 / 溢出返回 -1。0 秒是合法输入，由调用方按语义决定是否当「缺失」。
     * 包内可见：Poller 的 RelTime/TrackDuration 与 WebServer 的时长闸门共用同一口径。
     */
    static int hmsSeconds(String s) {
        if (s == null) return -1;
        String[] p = s.trim().split(":");
        if (p.length != 3) return -1;
        try {
            long h = Long.parseLong(p[0].trim());
            long m = Long.parseLong(p[1].trim());
            String secStr = p[2].trim();
            int dot = secStr.indexOf('.');
            if (dot >= 0) secStr = secStr.substring(0, dot); // 小数秒截掉，只取整秒
            long sec = Long.parseLong(secStr);
            if (h < 0 || m < 0 || m >= 60 || sec < 0 || sec >= 60) return -1;
            if (h > 596523L) return -1; // 596523:14:07 已超 Integer.MAX_VALUE 秒，先拦避免 long 乘回绕
            long total = h * 3600 + m * 60 + sec;
            if (total > Integer.MAX_VALUE) return -1;
            return (int) total;
        } catch (Exception e) { return -1; }
    }

    /** 记录里的时长（HH:MM:SS）折算秒；空串 / "null" / 00:00:00 / 非法 一律 -1（= 缺失）。 */
    private static int durationSeconds(String s) {
        int v = hmsSeconds(s);
        return v > 0 ? v : -1;
    }

    /** 秒 → "HH:MM:SS"（回填写入用：规范成标准三段格式，兼容上游带小数秒的串）。 */
    private static String formatHms(int sec) {
        return String.format(java.util.Locale.US, "%02d:%02d:%02d",
                sec / 3600, (sec % 3600) / 60, sec % 60);
    }

    /**
     * build 143: 时长回填——首轮投屏瞬间电视还没解析媒体，TrackDuration 常为 00:00:00
     * 就被写入记录；播放/下载期间电视稍后会报出真实时长，Poller 每次 pollOnce 都来这里补一次。
     * 只在「旧值为空/0」且「新值 > 0 秒」时覆盖；已有准确时长的绝不覆盖。
     * 不 touch、不改 record_date、不重排列表（投屏时间不该被补全刷新）；
     * 落盘失败回滚（A04 语义）；无变化不写盘。
     * @return true=确实回填并落盘成功
     */
    public synchronized boolean fillDurationIfMissing(String url, String duration) {
        if (url == null || url.isEmpty()) return false;
        int nu = durationSeconds(duration);
        if (nu <= 0) return false;
        for (int i = 0; i < records.size(); i++) {
            JSONObject o = records.get(i);
            if (!url.equals(o.optString("video_url", ""))) continue;
            int old = durationSeconds(o.optString("duration", ""));
            if (old > 0) return false; // 已有准确时长，绝不覆盖
            String oldVal = o.optString("duration", "");
            String newVal = formatHms(nu); // build 145: 规范成 HH:MM:SS（上游可能是 00:09:31.500 这种小数秒）
            try { o.put("duration", newVal); } catch (Exception e) { return false; }
            if (!save()) {
                try { o.put("duration", oldVal); } catch (Exception ignored) {}
                Log.e("CastList", "fillDuration rolled back: 落盘失败 #" + o.optInt("id"));
                return false;
            }
            Log.i("CastList", "fillDuration #" + o.optInt("id") + " " + oldVal + " -> " + newVal);
            return true;
        }
        return false;
    }

    /**
     * build 160（v37 评审 P2-05）：按 URL 查「已保存记录」是否仍缺「本轮已拿到」的元数据字段。
     *
     * 旧口径（Poller 里用本次 SOAP 值判断 metaMissing）有个窗口：标题与时长在同一轮到达时，
     * 时长先被 fillDurationIfMissing 回填、metaMissing 随即判 false 提前 return，
     * 走不到 store.add→fillMissing——记录里的占位标题「(无标题)」永远补不上。
     * 新口径：只看**已保存记录**缺什么、本轮能补什么；不改投屏时间与排序（不 touch）。
     *
     * @return true = 已存记录确有本轮可补的缺失字段（调用方值得再走一次 add→fillMissing）
     */
    public synchronized boolean metaMissingFor(String url, String title, String duration, String image) {
        if (url == null || url.isEmpty()) return false;
        for (int i = 0; i < records.size(); i++) {
            JSONObject o = records.get(i);
            if (!url.equals(o.optString("video_url", ""))) continue;
            // 标题：已存空/占位，且本轮拿到真实标题 → 缺
            String t = o.optString("title", "");
            if ((t.isEmpty() || "null".equals(t) || "(无标题)".equals(t))
                    && title != null && !title.isEmpty() && !"null".equals(title)
                    && !"(无标题)".equals(title)) {
                return true;
            }
            // 时长：已存缺失/0，且本轮拿到 >0 → 缺（fillDurationIfMissing 通常已在前面补过，此处兜底）
            if (durationSeconds(o.optString("duration", "")) <= 0
                    && duration != null && durationSeconds(duration) > 0) {
                return true;
            }
            // 封面：已存空，且本轮拿到 → 缺
            String img = o.optString("image_url", "");
            if ((img.isEmpty() || "null".equals(img))
                    && image != null && !image.isEmpty() && !"null".equals(image)) {
                return true;
            }
            return false; // 找到该 URL 的记录，判断完毕
        }
        return false; // 无记录（同 URI 会话必已入库），不触发补全
    }

    /**
     * 返回全部记录的快照（JSONArray）。
     *
     * v26 P4-4: 同一个 rev 下复用同一份深拷贝快照，不再每次「全量序列化 + 全量重新解析」。
     * 缓存有效性：所有写路径都以 save() 收尾——成功则 rev++、失败则整体回滚，
     * 因此 rev 变化即代表数据变化，缓存不会过期；尚未落盘的中间态不会进缓存。
     *
     * ⚠ 返回的是共享快照，调用方只能读：不要修改数组本身或其元素。
     *   现有 12 处调用方（列表渲染 / /api/list / /api/files / 清理映射 / 级联删除 等）
     *   已逐个核对为只读遍历。
     */
    public synchronized JSONArray all() {
        if (allCache != null && allCacheRev == rev) return allCache;
        try {
            JSONArray snap = new JSONArray(records.toString());
            allCache = snap;
            allCacheRev = rev;
            return snap;
        } catch (Exception e) { return new JSONArray(); }
    }

    /** P0-1: 按 id 查「活对象」，仅供 Store 内部写路径使用。
     *  调用方必须已持有 this 锁（本类 public 方法都是 synchronized），
     *  返回值是 records 里的同一个 JSONObject，put() 会直接改到原件、可被 save() 落盘。
     *  绝不可把活对象交给锁外的线程——那正是 P1-2 要修的逃逸问题。 */
    private JSONObject findLive(String id) {
        for (JSONObject o : records) {
            if (String.valueOf(o.optInt("id")).equals(id)) return o;
        }
        return null;
    }

    /** 按 id 查记录（对外只读）。复审 P1-2: 返回深拷贝——synchronized 锁在 return 时释放，
     *  旧实现把内部活对象交给锁外的调用方，Poller 的 touch/fillMissing 与下载线程
     *  并发读写同一个 JSONObject（内部普通 LinkedHashMap），可能读到中间态或 CME。
     *  外部若需写回，必须走 setFile()/setFiles()/setFavorite() 等同步方法；
     *   Store 内部写路径则走 findLive()，避免改到副本导致「返回成功但没落盘」。 */
    public synchronized JSONObject find(String id) {
        JSONObject live = findLive(id);
        if (live == null) return null;
        try { return new JSONObject(live.toString()); }
        catch (Exception e) { return null; }
    }

    // v4 P3-1: 删除 findByUrl()——它返回内部活对象，与 find() 的深拷贝约定不一致，
    // 且全工程无调用方；留着只会被未来某处误用、重新引入锁外并发读写。

    /**
     * M1: 批量写入「实际落盘文件名 file」与「同名另存标记 conflict」，只落盘一次。
     * 迁移旧记录时可能有上百条，逐条 save() 会反复 fsync，这里一次提交。
     * A04: 落盘失败整体回滚，绝不出现「内存已改、磁盘没改」。
     * @return 是否落盘成功
     */
    public synchronized boolean setFiles(List<String> ids, List<String> names, List<Boolean> conflicts) {
        if (ids == null || ids.isEmpty()) return true;
        if (names == null || conflicts == null
                || names.size() != ids.size() || conflicts.size() != ids.size()) return false;
        List<JSONObject> recs = new ArrayList<JSONObject>();
        List<String> oldFiles = new ArrayList<String>();
        List<Boolean> oldConfs = new ArrayList<Boolean>();
        for (int i = 0; i < ids.size(); i++) {
            // P0-1: 必须用活对象——find() 返回深拷贝，改副本 save() 落盘的是原件，写入会静默失效
            JSONObject o = findLive(ids.get(i));
            if (o == null) {
                Log.w("CastList", "setFiles: 记录不存在 #" + ids.get(i));
                return false;
            }
            recs.add(o);
            oldFiles.add(o.optString("file", ""));
            oldConfs.add(Boolean.valueOf(o.optBoolean("conflict", false)));
        }
        try {
            for (int i = 0; i < recs.size(); i++) {
                recs.get(i).put("file", names.get(i));
                recs.get(i).put("conflict", conflicts.get(i).booleanValue());
            }
        } catch (Exception e) {
            Log.w("CastList", "setFiles: " + e.getMessage());
            return false;
        }
        if (!save()) {
            try {
                for (int i = 0; i < recs.size(); i++) {
                    recs.get(i).put("file", oldFiles.get(i));
                    recs.get(i).put("conflict", oldConfs.get(i).booleanValue());
                }
            } catch (Exception ignored) {}
            Log.e("CastList", "setFiles rolled back: 落盘失败");
            return false;
        }
        return true;
    }

    /** M1: 单条记录写 file / conflict（下载前分配文件名时用） */
    public synchronized boolean setFile(String id, String name, boolean conflict) {
        List<String> ids = new ArrayList<String>();
        List<String> names = new ArrayList<String>();
        List<Boolean> confs = new ArrayList<Boolean>();
        ids.add(id);
        names.add(name);
        confs.add(Boolean.valueOf(conflict));
        return setFiles(ids, names, confs);
    }

    // ===== v18: 收藏 =====
    // 收藏状态直接写在记录 JSON 里（favorite=true/false + fav_date 收藏时间），
    // 好处：随 /api/export 导出、随 cast_playlist.json 落盘，重装/重启都保留；
    // 重复投屏 touch() 只改 record_date，不会丢收藏标记。
    private static final SimpleDateFormat FAV_DATE_FMT =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);

    /** 切换收藏。on=true 时写入当前收藏时间；on=false 时清除时间。返回是否成功（落盘失败也返回 false） */
    public synchronized boolean setFavorite(String id, boolean on) {
        // P0-1: 同上，写 favorite 必须改活对象，否则收藏点了存不上
        JSONObject o = findLive(id);
        if (o == null) return false;
        boolean oldFav = o.optBoolean("favorite", false);
        String oldDate = o.optString("fav_date", "");
        try {
            o.put("favorite", on);
            if (on) {
                synchronized (FAV_DATE_FMT) {
                    o.put("fav_date", FAV_DATE_FMT.format(new Date()));
                }
            } else {
                o.put("fav_date", "");
            }
            // A04: 落盘失败必须回滚，避免「点了收藏返回成功、刷新后却没收藏」
            if (!save()) {
                try { o.put("favorite", oldFav); o.put("fav_date", oldDate); } catch (Exception ignored) {}
                Log.e("CastList", "setFavorite rolled back: 落盘失败 #" + id);
                return false;
            }
            Log.i("CastList", "favorite #" + id + " = " + on);
            return true;
        } catch (Exception e) {
            Log.w("CastList", "setFavorite: " + e.getMessage());
            return false;
        }
    }

    /**
     * build 147 (OPT-04): 批量切换收藏——持锁内改完所有命中记录后只 save() 一次。
     * 语义与逐条 setFavorite() 相同：命中即重写 favorite/fav_date（on=true 时刷新收藏时间），
     * 落盘失败整体回滚并返回空列表；返回实际生效的 id（按传入顺序）。
     */
    public synchronized List<String> setFavoriteBatch(List<String> ids, boolean on) {
        List<String> done = new ArrayList<String>();
        if (ids == null || ids.isEmpty()) return done;
        List<JSONObject> touched = new ArrayList<JSONObject>();
        List<Boolean> oldFav = new ArrayList<Boolean>();
        List<String> oldDate = new ArrayList<String>();
        // build 154 (N-2): 同一 id 传两次时，第二次捕获到的「原值」已经是本轮改过的值
        // ⇒ 回滚会恢复成错的值、返回的 count 也虚高。这里按 id 去重（保留首次出现顺序）。
        Set<String> seen = new HashSet<String>();
        try {
            for (int i = 0; i < ids.size(); i++) {
                String id = ids.get(i);
                if (id == null || !seen.add(id)) continue;
                JSONObject o = findLive(id);
                if (o == null) continue;
                oldFav.add(o.optBoolean("favorite", false));
                oldDate.add(o.optString("fav_date", ""));
                // build 154 (N-2): 先登记再改 —— 若下面的 put 抛异常，这条记录也必须能被回滚覆盖
                // （改前是先改后登记，抛异常时这条记录落在回滚范围之外）。
                touched.add(o);
                o.put("favorite", on);
                if (on) {
                    synchronized (FAV_DATE_FMT) {
                        o.put("fav_date", FAV_DATE_FMT.format(new Date()));
                    }
                } else {
                    o.put("fav_date", "");
                }
                done.add(id);
            }
        } catch (Exception e) {
            rollbackFavorites(touched, oldFav, oldDate);
            done.clear();
            Log.w("CastList", "setFavoriteBatch: " + e.getMessage());
            return done;
        }
        if (touched.isEmpty()) return done;
        // A04 同款：落盘失败必须回滚，避免「点了收藏返回成功、刷新后却没收藏」
        if (!save()) {
            rollbackFavorites(touched, oldFav, oldDate);
            done.clear();
            Log.e("CastList", "setFavoriteBatch rolled back: 落盘失败，" + touched.size() + " 条已恢复");
            return done;
        }
        for (String id : done) Log.i("CastList", "favorite #" + id + " = " + on);
        return done;
    }

    /** build 147 (OPT-04): 批量收藏落盘失败时逐条恢复 favorite/fav_date（倒序）。 */
    private void rollbackFavorites(List<JSONObject> touched, List<Boolean> oldFav, List<String> oldDate) {
        for (int k = touched.size() - 1; k >= 0; k--) {
            try {
                JSONObject o = touched.get(k);
                o.put("favorite", oldFav.get(k));
                o.put("fav_date", oldDate.get(k));
            } catch (Exception ignored) {}
        }
    }

    /** 该记录是否已收藏 */
    public synchronized boolean isFavorite(String id) {
        JSONObject o = find(id);
        return o != null && o.optBoolean("favorite", false);
    }

    /** 收藏数量（页签角标用） */
    public synchronized int favoriteCount() {
        int n = 0;
        for (JSONObject o : records) if (o.optBoolean("favorite", false)) n++;
        return n;
    }

    public synchronized int size() { return records.size(); }

    /** v18 P3-1: 该 URL 是否在 10 分钟内被删过——Poller 据此跳过重建重下。 */
    public synchronized boolean isRecentlyDeleted(String url) {
        if (url == null || url.isEmpty()) return false;
        sweepDeletedUrls();
        return deletedUrls.containsKey(url);
    }

    /** v20 P3-1: 清过期条目并设上限（200）——旧实现只在被查询的那一条上过期，其余永久无界增长。 */
    private void sweepDeletedUrls() {
        long now = System.currentTimeMillis();
        if (!deletedUrls.isEmpty()) {
            List<String> dead = new ArrayList<>();
            for (Map.Entry<String, Long> e : deletedUrls.entrySet()) {
                if (now - e.getValue() > 10L * 60 * 1000) dead.add(e.getKey());
            }
            for (String k : dead) deletedUrls.remove(k);
        }
        while (deletedUrls.size() > 200) {
            String oldestKey = null;
            long oldest = Long.MAX_VALUE;
            for (Map.Entry<String, Long> e : deletedUrls.entrySet()) {
                if (e.getValue() < oldest) { oldest = e.getValue(); oldestKey = e.getKey(); }
            }
            if (oldestKey == null) break;
            deletedUrls.remove(oldestKey);
        }
    }

    /** v20 P3-1: 只给「当前正在播的 URL」记 tombstone（其它 URL 的删除不该吞掉用户重投）。 */
    public synchronized void markDeleted(String url) {
        if (url == null || url.isEmpty() || !url.equals(lastIngestedUrl)) return;
        deletedUrls.put(url, System.currentTimeMillis());
        sweepDeletedUrls();
    }

    /** v20 P3-1: 重投例外——进度回退（从头重播）或新投屏时清掉 tombstone。 */
    public synchronized void clearDeleted(String url) {
        if (url != null) deletedUrls.remove(url);
    }

    /**
     * v30: 按 id 彻底删除一条播放历史记录。
     * 必须同步清理 seenUrls，否则同一视频再次投屏时会被误判为重复、只 touch 而不再入库。
     */
    public synchronized boolean delete(String id) {
        List<String> one = new ArrayList<>();
        one.add(id);
        return deleteIds(one) > 0;
    }

    /**
     * v31: 批量删除多条记录（级联删除用）。
     * 一次 save() 落盘，避免逐条删除时反复写文件（同一视频可能有 30 条记录）。
     * 同步清理 seenUrls，防止同视频再次投屏被误判重复。
     * A04: 落盘失败时整体回滚（记录与 seenUrls 恢复原位），并返回 0，
     *      调用方据此判定「记录未提交、文件应保留」，不再出现假成功。
     * @return 实际删除成功条数（落盘失败返回 0）
     */
    public synchronized int deleteIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        Set<String> target = new HashSet<>(ids);
        List<Integer> idx = new ArrayList<Integer>();
        List<JSONObject> removed = new ArrayList<JSONObject>();
        List<String> markedUrls = new ArrayList<String>(); // v20 P3-1: 回滚时要撤销的 tombstone
        for (int i = records.size() - 1; i >= 0; i--) {
            JSONObject o = records.get(i);
            if (!target.contains(String.valueOf(o.optInt("id")))) continue;
            idx.add(i);
            removed.add(o);
            records.remove(i);
            String url = o.optString("video_url", "");
            if (!url.isEmpty()) {
                seenUrls.remove(url);
                // v18 P3-1: tombstone——删除记录后 10 分钟内同一 URL 不再重建重下
                // （电视还在播该 CurrentURI，Poller 每 10s 会当成新投屏重新入库+自动下载）
                // v20 P3-1: 只给「当前正在播的 URL」记，自动清理批量删旧记录不再写满 map
                if (url.equals(lastIngestedUrl)) {
                    deletedUrls.put(url, System.currentTimeMillis());
                    markedUrls.add(url);
                }
            }
            Log.i("CastList", "DELETE RECORD #" + o.optInt("id") + " " + o.optString("title"));
        }
        int n = removed.size();
        if (n == 0) return 0;
        if (!save()) {
            // idx / removed 是倒序收集的（索引从大到小），从最小索引开始插回不会错位
            for (int k = idx.size() - 1; k >= 0; k--) {
                JSONObject o = removed.get(k);
                records.add(idx.get(k), o);
                String url = o.optString("video_url", "");
                if (!url.isEmpty()) seenUrls.add(url);
            }
            // v20 P3-1: 落盘失败回滚时撤销本次写入的 tombstone，否则记录在、却 10 分钟内无法重建
            for (String u : markedUrls) deletedUrls.remove(u);
            Log.e("CastList", "deleteIds rolled back: 落盘失败，" + n + " 条记录已恢复");
            return 0;
        }
        sweepDeletedUrls();
        return n;
    }
}
