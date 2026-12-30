# 更新日志

本文件只记录**对外发版版本**（`AndroidManifest.xml` 里的 `versionName`）。
网页右上角的 `build NN` 是**内部构建序号**，与产品版本无关，不在此记录。

## 2.7 — 2026-12-31

对应内部构建 build 155~156，versionCode=26 / versionName=2.7（TV 与手机统一）。
**来源**：build 155 = HLS 下载时长回填（用户需求）；build 156 = v35 独立复审唯一 P4（F12-R）修复。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持；接口与数据格式不变。**

### 🔧 TV 端（build 155：HLS 下载时长回填）
- HLS（m3u8）下载完成后，如果这条记录还没有时长（为空或 `00:00:00`），会自动按 m3u8 分片列表（`#EXTINF`）累加出总时长并补上，列表中与其他视频一样显示 `HH:MM:SS`。
- 只在时长缺失时回填：电视端已报到准确时长的不覆盖；m3u8 里没有 `#EXTINF` 解析不出时保持原样，不写坏数据。
- 直播流（无 `#EXT-X-ENDLIST` 的 m3u8）快照不补时长。

### 🔧 TV 端（build 156：收藏页排序竞态修复 · v35 复审 P4 F12-R）
- 收藏页快速连续切换排序（按收藏时间 / 按日期 / 按名称 / 按大小）时，先发的旧请求若后到，不再覆盖后发新排序的结果；列表顺序与排序栏高亮不再错位。

### 📦 发布物变化
- Release zip 更名 `tvguo-castlist-tv-2.7.zip`，仍为 6 个文件全部扁平放置：`tvguo-castlist-tv-2.7.apk + 电视果6-打开面板.bat + tvguo-open_panel.ps1 + 电视果6-开启WebDAV.bat + tvguo-favpull.ps1 + 电视果6-收藏批量下载.bat`。
- 手机版同步升至 2.7（`versionCode=26`），手机端功能无变化，与 TV 内嵌包逐字节一致；需重新扫码安装（第 32 次）。

## 2.6 — 2026-12-31

对应内部构建 build 152~154，versionCode=25 / versionName=2.6（TV 与手机统一）。
**来源**：v34 独立复审（`docs/reviews/v34/105-独立复审-v34.md`）的整改批次 A / B / C / D **全部落地**。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持；接口与数据格式不变。**

### 🔧 TV 端（build 152：批次 A）
- 收藏页批量工具条：补 `.clip-bulk[hidden]{display:none}`，片库为空或无可勾选记录时不再常驻。
- 收藏卡片同时显示「投屏 … · 收藏 …」两个时间，不再只看收藏时间。
- 收藏页「按名称」改为按**标题**排序（空标题回退文件名）。
- 收藏排序改为按**请求快照**排序，翻页 / 切页时不再串序。
- 收藏页「下载」按钮失败后可重试，不再一次失败后永久禁用。
- 状态页上传 APK 增加 60 秒超时并复位，避免长时间转圈。
- 网页前端两处 `innerHTML` 改 `textContent`；状态页 `cpuModel` 输出转义。
- **附带**：批次 0 的收藏批量下载脚本修复（S2 / S4 / S5）**首次真正进入 APK**（面板下发脚本路径此前从未带上修复）。

### 🔧 手机端（build 153：批次 B）
- 卡片四个按钮（播放 / 收藏 / 下载 / 删除）**真正一行等宽**：竖屏容器改为 MATCH_PARENT、横屏改为 0dp + weight=1f，weight 实际生效（四按钮总宽恒等于卡片宽，窄屏 / 大字体不再溢出）。
- 列表 / 收藏 / 搜索三处空态提示文字色跟随主题切换（深色主题下不再对比度不足）。
- 下拉刷新触发分支补「提示条置可见」：快速下滑后直接抬起也能看到「⟳ 刷新中…」。

### 🔧 构建链（批次 C）
- `build_all.sh` 发布改为**原子替换**（同目录临时名 + mv 覆盖）+ `ERR` trap 回滚，中途失败不再留下半截 APK 或「新手机包 + 旧 TV 包」的不配套产物。
- 手机包 `versionCode` 闸门抽成**共享唯一实现** `apk_project/_mobile_gate.sh`，5 个构建脚本共同引用（历史变体不再各抄一份而漂移）。
- 收尾 `md5sum` 改 Python `hashlib`：产物缺失即失败，不再以非零退出掩盖已成功的发布。

### 🔧 观察项与脚本收尾（build 154：批次 D）
- DLNA NOTIFY 监听引入**代次号**：旧监听线程即便因 `close()` 未能立即唤醒而滞留，醒来后也只会丢弃该包，**不再处理任何 NOTIFY**（消除最长约 15 秒的双监听窗口）。
- 轮询 SOAP 先读 HTTP 状态码：4xx / 5xx 归为「服务异常」单独告警，**不再误判成「设备不可达」**而白白触发一次重新发现（真不可达仍按原逻辑重新发现）。
- 收藏批量切换按 id 去重 + 先登记再改，修复「重复 id 导致条数虚高」与「落盘失败时回滚覆盖不全」。
- `电视果6-开启WebDAV.bat`：重启 WebClient 失败时明确提示并退出，不再无条件打印「完成。」。
- `tvguo-open_panel.ps1`：找不到设备时以退出码 2 结束，配套 bat 增加提示。

### 📦 发布物变化
- Release zip 更名 `tvguo-castlist-tv-2.6.zip`，仍为 6 个文件全部扁平放置：`tvguo-castlist-tv-2.6.apk + 电视果6-打开面板.bat + tvguo-open_panel.ps1 + 电视果6-开启WebDAV.bat + tvguo-favpull.ps1 + 电视果6-收藏批量下载.bat`。
- 手机版同步升至 2.6（`versionCode=25`），与 TV 内嵌包逐字节一致；需重新扫码安装（第 31 次）。

## 2.5 — 2026-12-30

对应内部构建 build 150~151，versionCode=24 / versionName=2.5（TV 与手机统一）。
**来源**：界面与交互改进建议（UI-01~19）第一批 + 第二批全部落地，外加 build 150 的 3 项用户点名改动。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持；接口与数据格式不变。**

### 网页面板
- **播放列表分页**：页首四个按钮去掉箭头，与页尾一致（到首页 / 上一页 / 下一页 / 到尾页）；取消勾选「分页显示（每页 50 条）」时两排分页按钮一起隐藏；页尾按钮也同步禁用态；「全选本页」再点一次可取消（按钮文案随之变「☑ 取消全选本页」）。
- **空态文案**：筛选没结果不再误报「还没有投屏记录」，分四种情形提示（片库真空 / 关键词没命中 / 筛选没命中 / 两者都没命中）；文案不再提「下次轮询」。
- **收藏页排序**：与管理页对齐为「按收藏时间 ↓ / 按日期 ↓ / 按名称 ↑ / 按大小 ↓」，再点一次切正/倒序。
- **外观设置**：弹窗内 Tab 焦点闭环、关闭后焦点回到触发按钮；打开时高亮当前预设；「恢复默认」改为只预览（点「保存」才生效）；主题派生补上卡片底色/边框/次要文字（`--tint/--line/--muted`），换暖橙金/石墨灰等主题不再残留墨绿色系；自定义主色的文字颜色改按对比度自动选黑/白。
- **管理页**：收藏/取消收藏请求在途防重、失败文案按方向区分；「✕ 删除选中」显示勾选数量并改用与其它删除按钮一致的配色；批量删除时按钮显示进度（删除中 x/y）并禁用重复提交。
- **状态页**：上传 APK 时禁用文件选择、显示进度条；失败或结束后可重新选择同一文件；安装成功/失败/过期/超时同步更新提示。
- **其它**：勾选框点击区放大并补读屏名称；手机浏览器下按钮触摸目标抬到 44px；窄屏导航改 3 列；收藏页「下载」按钮防重复点击。

### 手机版
- 搜索页可选条目超过 500 条时，全选后按钮正确变「☑ 取消全选」。
- 卡片四个按钮改为一行等宽（播放 / 收藏 / 下载 / 删除），窄屏或大字体下不再裁掉「✕ 删除」。
- 下拉刷新阈值改用 dp 并识别斜向滑动（不同屏幕密度手感一致）；列表页与收藏页新增空态提示；手动输入 IP 改为数字键盘并校验 IPv4；页签改为圆角带按压反馈；元信息不再出现空字段分隔符。

### 发布物变化
- Release zip 更名 `tvguo-castlist-tv-2.5.zip`，仍为 6 个文件全部扁平放置：`tvguo-castlist-tv-2.5.apk + 电视果6-打开面板.bat + tvguo-open_panel.ps1 + 电视果6-开启WebDAV.bat + tvguo-favpull.ps1 + 电视果6-收藏批量下载.bat`。
- 手机版同步升至 2.5（`versionCode=24`），与 TV 内嵌包逐字节一致；需重新扫码安装（第 30 次）。

## 2.4 — 2026-12-30

对应内部构建 build 147~149，versionCode=23 / versionName=2.4（TV 与手机统一）。
**来源**：一轮代码性能优化（基于只读优化清单 17 项落地 13 项，并带出复核的 3 项非阻塞收尾）。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持；HLS/m3u8 链路未改动。** 界面、接口与数据格式不变。

### ⚡ 性能优化（build 147~148）
- **请求读取与页面响应更轻**：请求输入流加内存缓冲，请求头解析更快；页面内的二维码脚本（`/qr.js`，56KB）添加版本参数与 5 分钟浏览器缓存，二次打开不再重新下载。
- **磁盘统计与目录扫描合并**：面板首页、`/api/list` 与状态页单次请求只做一次磁盘容量查询与一次目录扫描（原先一次请求可多达 8 次系统调用 + 逐条文件状态查询）。
- **收藏批量切换只写盘一次**：管理页按文件名切换收藏时，同名多条记录合并为一次落盘（落盘失败整批回滚，不会半成功）。
- **正则只编译一次**：颜色值校验、文件名净化、DLNA 模板匹配、主机端口解析等改用预编译规则，不再每次调用重新编译。
- **手机端主题未变不重绘**：TV 主题色没变时（下拉刷新 / 切页签），手机端不再触发三个列表的全量重绘。
- 其他小优化：系统负载与反射调用缓存、DLNA 响应解析少拷贝、清理磁盘空间时目录只遍历一遍、数据指纹单循环拼接、媒体头字符集常量。

### 🔧 复核收尾（build 149）
- 面板首页统计栏复用同一次目录扫描与容量查询（仅剩 1 次扫描 + 1 次查询）。
- 系统负载解析复用预编译的空白分割规则。
- 修正 README 中一处上一版号笔误。

### 📦 发布物变化
- Release zip 更名 `tvguo-castlist-tv-2.4.zip`，仍为 6 个文件全部扁平放置：`tvguo-castlist-tv-2.4.apk + 电视果6-打开面板.bat + tvguo-open_panel.ps1 + 电视果6-开启WebDAV.bat + tvguo-favpull.ps1 + 电视果6-收藏批量下载.bat`。
- 手机版同步升至 2.4（`versionCode=23`），与 TV 内嵌包逐字节一致；需重新扫码安装（第 29 次）。

## 2.3 — 2026-12-29

对应内部构建 build 143~146，versionCode=22 / versionName=2.3（TV 与手机统一）。
**来源**：补齐「投屏记录时长补全」双保险，并完成 v31 / v32 / v33 三轮独立复审整改。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持；HLS/m3u8 链路未改动。**

### ✨ 新功能：投屏记录时长自动补全
- **播放期间回填**：快速切换投屏时电视常来不及解析媒体，导致记录时长停在 `00:00:00`。现在播放 / 下载期间电视一旦报出真实时长就自动补上（60 秒兜底轮询），不改动投屏时间、不重排列表、不覆盖已有准确时长。
- **下载完成后文件兜底**：电视始终报不出时长时，普通下载完成会从 mp4 容器（`moov/mvhd`）直接解析时长回填，快速连投也不会漏掉；解析失败保持原值，不写坏数据。

### 🔧 内部复审整改（build 145：v31）
- `DurationProbe` 改用 `FileInputStream.getChannel()`（API 1），兼容 minSdk 21 的 Android 5.0~7.1，避免旧 API 26 调用在老设备抛 Error 把下载线程打死。
- 解析器防止畸形 / 截断 MP4 死循环：box 结束位置夹紧 EOF、循环保证前进、读满校验；`size==1` 的 64 位 largesize 按 16 字节头与正确偏移解析。
- 统一时长口径：兼容 `00:00:00.000` 这类带小数秒的 DLNA `TrackDuration`，long 计算防溢出并校验分秒范围；回填统一写成 `HH:MM:SS`。
- 新增 `DurationProbeTest`（26 项）与 `StoreDurationTest`（34 项）正式单测。

### 🔧 内部复审整改（build 146：v32）
- `DurationProbe.boxEnd` 补普通 box `size` 下界检查（非法 2~7 夹到 EOF），消除畸形 MP4 以 2~7 字节步进慢扫占用下载线程的问题；补 4 例回归单测。

### 📦 发布物变化
- Release zip 更名 `tvguo-castlist-tv-2.3.zip`，仍为 6 个文件全部扁平放置：`tvguo-castlist-tv-2.3.apk + 电视果6-打开面板.bat + tvguo-open_panel.ps1 + 电视果6-开启WebDAV.bat + tvguo-favpull.ps1 + 电视果6-收藏批量下载.bat`。
- 手机版同步升至 2.3（`versionCode=22`），与 TV 内嵌包逐字节一致；需重新扫码安装。

## 2.2 — 2026-12-28

对应内部构建 build 141~142，versionCode=21 / versionName=2.2（TV 与手机统一）。
**来源**：落实 v30 独立复审的 4 个 P3 + 4 个 P4 代码修复，并补齐发布仓库遗漏的收藏批量下载脚本。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持。**

### 🔧 内部复审整改（build 141：4 个 P3）
- **发布副本清单回退**：TV Manifest 显式声明 `minSdkVersion=21` / `targetSdkVersion=30`，避免通用构建或 IDE 构建退回旧默认行为；`BootReceiver` 增加 `INTERACT_ACROSS_USERS_FULL` 发送方权限门禁，同时保留 adb 显式广播启动方式。
- **手机端批删生命周期与 UI 线程**：确认框回调增加 `isFinishing()` / `isDestroyed()` 守卫；批删后的勾选计数清理统一切回主线程，避免后台线程直接操作 UI。
- **网页勾选状态还原**：SSE 重建列表后按 `libPicked` 恢复复选框，并剔除已不在 DOM 的记录 id，避免「按钮显示已选、复选框却全空」及幽灵 id 提交。
- **recordbatch 收尾**：历史记录批删真正落盘后，同步清理对应下载任务状态与 `.part` 残留；落盘失败回滚时保留任务状态。

### 🔧 内部复审整改（build 142：4 个 P4）
- **网页批量栏常显条件修正**：只要当前 DOM 存在可勾选记录就显示批量栏，不再仅限「未下载」筛选，消除「能勾选却找不到删除入口」。
- **网页批删 500 条上限明示**：超过 500 条时按 id 降序保留最新 500 条，确认框明确提示本次未提交条数，不再由服务端静默截断。
- **手机端全选上限与 409 清理**：全选状态按 `min(可选数, 500)` 判定，可正常再次点击取消；批删成功或 409 签名失效后统一清空旧勾选。
- **HLS 估算触发修正**：估算时机改看「已处理分片数」，前 20 片即使含 0 字节分片也不会漏掉空间估算；无有效样本或已是最后一片时仍不估算。

### 📦 发布物变化
- Release zip 更名 `tvguo-castlist-tv-2.2.zip`，6 个文件全部扁平放置：`tvguo-castlist-tv-2.2.apk + 电视果6-打开面板.bat + tvguo-open_panel.ps1 + 电视果6-开启WebDAV.bat + tvguo-favpull.ps1 + 电视果6-收藏批量下载.bat`。
- 发布仓库 `scripts/` 补齐此前遗漏的 `电视果6-收藏批量下载.bat` 与 `tvguo-favpull.ps1`，与 Release zip 内的收藏批量下载工具一致。

## 2.1 — 2026-12-28

对应内部构建 build 130~140，versionCode=20 / versionName=2.1（TV 与手机统一）。
**来源**：v2.0 之后集中做「清理历史记录」与「搜索筛选」两条主线 —— 播放列表里那些**电视果上没有对应文件**的旧记录终于能一次性批量清掉；同时把内部独立复审（v29）发现的一致性问题修掉。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持。**

### ⭐ 播放列表：筛选 + 勾选批量删除「没有视频的历史记录」（build 137）
- 工具条新增「全部状态 / 已下载 / 未下载」筛选下拉，选项带**实时计数**（按当前关键词口径；关键词为空时 = 片库全量分布）。
- 卡片上**只有「电视果上没有对应文件」的条目才渲染勾选框** —— 批量删除因此在结构上就碰不到已下载的视频。
- 新增 `☐ 全选本页` / `✕ 删除选中（N）`：删除前弹预览（条数、标题、收藏条数、跳过条数），确认后带签名提交；记录集合变了返回 409 拒绝误删。
- 服务端新增 `RecordBatch`（纯静态）与两个接口 `/api/recordbatchpreview`、`/api/recordbatch`；**只删历史记录，绝不连带删用户的视频文件**。

### ⭐ 手机端搜索页同步做（build 137~139）
- 手机 App 搜索页加同样的三档筛选 + 无文件条目的勾选框 + 批量删除，与网页端走同一套服务端接口。
- **修 bug**：原手机搜索页沿用 build 80 时代「必须输入关键词才出结果」的实现 —— 空关键词时整页空白，三个筛选按钮也全部失效（网页端则正常）。现在与网页端同口径：**空关键词 = 显示当前全部记录**。
- 搜索页补**空态提示**：有词无结果 / 片库为空 / 筛选后为空，三种文案分开，不再是一片白。
- 筛选按钮带**实时计数**；`☐ 全选` 与 `✕ 删除选中（N）` 移到**列表底部的操作栏**，顶部筛选行只留三档筛选。

### ⭐ HLS 空间预检改实测外推（build 135）
- 旧口径「分片数 × 单片估大小 × 1.2」对长片误差可达 +78%；改为**前 20 片实测均值外推 + 1.1 余量**，真机实测误差降到 **-3.05%**（整片预计口径）/ **-4.72%**（剩余需求口径）。
- 收藏标记变更打点，便于定位收藏异常。

### ⭐ 播放列表分页导航（build 136）
- 页首分页条与列表末尾导航行统一为「到首页 上一页 下一页 到尾页」，末尾一栏右对齐。

### 🔧 内部复审整改（build 140）
- v29 独立复审的 **P4-2**：空间清理批量删除原先忽略 `deleteIds()` 的返回值 —— 落盘失败回滚后仍会移除任务状态，造成「文件已删 / 记录还在 / 任务状态消失」不一致。改为只在真删掉记录时才回收任务状态，与另两处删除路径写法统一。

### 📦 发布物变化
- Release zip 更名 `tvguo-castlist-tv-2.1.zip`，仍 6 个文件扁平放置：`tvguo-castlist-tv-2.1.apk + 电视果6-打开面板.bat + tvguo-open_panel.ps1 + 电视果6-开启WebDAV.bat + tvguo-favpull.ps1 + 电视果6-收藏批量下载.bat`。

### 🖥️ 真机验证（2026-12-28，192.168.0.105）
- build 140 部署后：面板徽标 `build 140`、首页显示「手机版 V2.1」、记录 298 / 文件 125 前后不变；三处手机包 md5 与 TV 内嵌包逐字节一致；`aapt2 dump badging` 确认 TV 与手机均为 `versionCode=20` / `versionName=2.1`。

## 2.0 — 2026-12-27

对应内部构建 build 127~129，versionCode=19 / versionName=2.0（TV 与手机统一）。
**来源**：v1.9 之后集中改进「电脑端脚本」与「手机端连接健壮性」：脚本不再写死设备 IP、统一改名前缀并中文化，手机端在电视果重启 / 换 IP 后可自愈。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持。**

### ⭐ 电脑端脚本全面改名 + 中文化（build 127~128）
- 统一前缀：`打开电视果面板.bat → 电视果6-打开面板.bat`、`开启WebDAV.bat → 电视果6-开启WebDAV.bat`、`收藏批量下载.bat → 电视果6-收藏批量下载.bat`、`open_panel.ps1 → tvguo-open_panel.ps1`、`favpull.ps1 → tvguo-favpull.ps1`；`/api/favpack` 下发 zip 内 `favpull.ps1` 同步改名 `tvguo-favpull.ps1`（启动器 `收藏视频下载.bat` 条目名不变），页面提示文案同步。
- 两个界面 bat 全中文提示；**修复 `chcp 65001` + UTF-8 下 cmd 按字节偏移重读脚本、中文行被拆成命令执行的问题**（`'手动指定' is not recognized`），改为 GBK + `chcp 936`。

### ⭐ 脚本不再写死 IP：地址自动发现（build 127）
- `tvguo-favpull.ps1` / `tvguo-open_panel.ps1` 内置四级查找：**上次地址缓存 → 脚本生成时地址 → SSDP 广播 → 扫本机所在网段(18090)**；每个候选都要过 `/api/list` 的 `records` 指纹校验，防止误连同网段其它服务；命中后写缓存，下次 1 秒内直连。`-Ip` 手动指定保留。
- 电视果 DHCP 换 IP 后（实测当天 .104 → .105 → .106 → .107 → .105 多次漂移），旧版要回面板重新下载脚本，新版直接自动找回。
- 「打开面板」大提速：SSDP 收到应答后静默 0.7 秒即停（不再固定等满 7 秒）、扫网段 64 并发/波、命中即停——实测全程从约 10~16 秒降到 1~4 秒，缓存命中 0.5 秒。

### ⭐ 手机端：下拉刷新失败自动重连（build 128）
- 旧版：电视果重启 / DHCP 换 IP 后，手机端下拉刷新只弹「加载失败」，界面停在旧 IP、又看不到「重新探测」按钮，只能杀 App 重开。
- 新版：`loadData` / `loadFavs` 失败先对当前地址探活——设备在线按瞬时错误提示；不可达 / 超时则**自动重新探测并重连**，IP 变化时提示「电视果地址已变化：旧 → 新」；找不到才回未连接界面；15 秒冷却防连环重连。实测电视果换 IP 后手机下拉刷新即恢复。

### 📦 发布物变化
- Release zip 更名 `tvguo-castlist-tv-2.0.zip`，仍 6 个文件扁平放置：`tvguo-castlist-tv-2.0.apk + 电视果6-打开面板.bat + tvguo-open_panel.ps1 + 电视果6-开启WebDAV.bat + tvguo-favpull.ps1 + 电视果6-收藏批量下载.bat`。

### 🖥️ 真机验证（2026-12-27，192.168.0.105）
- build 129 部署后：5 页徽标 `build 129`、首页显示「手机版 V2.0」、14 条路由全 200、570 条记录 / 396 个文件前后一致；`/api/favpack` 下发 zip 含 `tvguo-favpull.ps1`（`$HintIp` 按当前 IP 插值、带 BOM）；`/mobile.apk` 与本地新手机包 md5 一致；两个 bat 实测中文输出无报错；手机端实测电视果换 IP 后下拉刷新自动重连成功。

## 1.9 — 2026-12-26

对应内部构建 build 121~126，versionCode=18 / versionName=1.9（TV 与手机统一）。
**来源**：在 v1.8「DLNA 自动发现 + 事件驱动」之上，新增「收藏视频批量下载」能力，并修复西瓜视频直链被误判为 HLS 的下载阻断缺陷。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持。**

### ⭐ 新增：收藏视频批量下载（build 121~124）
- 面板新增「收藏批量下载」入口，一键下发 PowerShell 脚本，把收藏夹里的视频批量下载到电脑。
- TV 端新增 `/api/favpack`：动态生成 `收藏视频下载.bat + favpull.ps1` zip，脚本内 `__IP__/__PORT__` 由服务端按当前设备插值。
- **P3-1 安全修复（build 124）**：`sendFavPack` 改为优先取请求 `Host` 头（对外可见 IP）插值，恶意 Host 头逐字符过滤（仅允许 `[0-9a-fA-F:.\[\]]`），非法或缺失回退本机地址，消除脚本注入风险。

### 🔍 修复：西瓜视频直链误判为 HLS（build 125）
- **根因**：西瓜 mp4 直链的 `rc=` base64 参数里恰好含子串 `M3U8`（如 `…aUBpM3U8NGo5…`），被 `url.contains("m3u8")` 误判为 HLS，把 241MB mp4 当 m3u8 文本读，撞 2MB 上限报「m3u8 过大」。
- **修复**：HLS 判定先去掉 query 串、只看路径部分是否含 `m3u8`，不再被参数值误导。

### 🔧 调整：收藏下载目录改名（build 126）
- 收藏批处理默认下载目录由「收藏视频」改为「**电视果6收藏视频**」（`favpull.ps1` 根目录版与 App 内嵌模板同步修改；bat 内 zip entry 名「收藏视频下载.bat」保持不变）。

### 📦 发布物变化
- Release zip 在原有「TV apk + 打开电视果面板.bat + open_panel.ps1 + enable_webdav.bat」基础上，**新增 `favpull.ps1` 与 `收藏批量下载.bat` 两个收藏批处理文件**（共 6 个，仍全部扁平放在根目录）。

### 🖥️ 真机验证（2026-12-26，192.168.0.104）
- build 126 部署后：面板徽标 `build 126`；`/api/favpack` 生成的 `favpull.ps1` 目录名为「电视果6收藏视频」、`$Ip/$Port` 插值正确；build 125 部署后西瓜 id 958 重下成功（HLS 误判已消除）。

## 1.8 — 2026-12-25

对应内部构建 build 118~119，versionCode=17 / versionName=1.8（TV 与手机统一）。
**来源**：电视果系统 DLNA 服务端口从 `39620` 漂移到 `39630`，导致投屏录制静默失效；据此完成「端口自动发现 + 事件驱动」两条链路升级。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持。**

### 🔍 修复：DLNA 端口漂移导致不录视频（build 118）
- **根因**：`Poller.java` 与 `WebServer.soapDlna()` 均硬编码 `127.0.0.1:39620`，而设备 DLNA 已改到 `39630`；SOAP 连接失败被静默吞异常，每 10 秒空转一次。连带「电视播放」按钮与开机自动重播一并失效。
- **新增 `DlnaLocator.java` 发现层**：以「被动监听 SSDP NOTIFY（`bind(1900)` + `joinGroup(239.255.255.250)`）」为主，主动 M-SEARCH 与端口探测 `39630/39631/39620/39621` 兜底；解析 `URLBase` + AVTransport service 块内的 `controlURL` / `eventSubURL` 拼绝对地址，发 `GetMediaInfo` 验证；LOCATION 变化即重解析。
- **`Poller` / `WebServer.soapDlna()` 去硬编码**：统一走 `DlnaLocator`；DLNA 不可达时按 1 分钟节流告警并触发重发现，不再静默失败。
- **权限**：`AndroidManifest.xml` 增加 `ACCESS_WIFI_STATE` / `CHANGE_WIFI_MULTICAST_STATE`（普通权限，用于组播锁）。

### ⚡ 升级：AVTransport 事件驱动（build 119）
- **订阅管理**：新增 `SUBSCRIBE` / 到期前 60 秒 `RENEW` / `UNSUBSCRIBE`（裸 socket，实测 `HttpURLConnection` 不支持这些方法），租约 300 秒、断线自动重订阅。
- **回调入口**：`WebServer` 新增 `NOTIFY /upnp-cb`（限本路径、正文上限 64KB、先回 200 再处理，避免 DLNA 服务重试）。
- **事件当触发器**：实测设备 `LastChange` **不含 `CurrentTrackURI`**，故收到事件后立即拉 `GetMediaInfo` + `GetPositionInfo`；轮询由 10 秒降为 **60 秒兜底**，并加 1 秒最小间隔防事件连发风暴。
- **顺带修复 TOUCH 风暴**：`sameSession` 的进度窗口由写死 20 秒（按 10 秒轮询设计）改为「距上次提交的经过秒数 + 20 秒抖动」，进度倒退仍判为重播；事件到入库实测 **181ms**（旧实现最长 10 秒），稳态无无意义的写盘与 SSE 全量刷新。

### 🔧 审查修复：订阅生命周期竞态（build 120，v21 + v22 复审整改）
- **v21 整改**：`httpGetText()` 透传 HTTP 状态（4xx/5xx 不再吞成空响应）；`serveFile()` 的 fd 入 `finally` 回收；服务销毁时 `UNSUBSCRIBE` 改后台异步线程（主线程不再阻塞数秒）；删除与发布之间补 `discardIfOrphaned()` 复核；`Poller` 日志改 URI 短哈希脱敏；`onNotifyBody()` 去重/计数加锁；快速重启不再因旧订阅线程 `isAlive` 跳过新线程。
- **v22 整改**：订阅引入**代次（subGen）**——`subscribe()/renew()` 返回本次结果，旧代次线程不得回写共享字段，消除快速重启后的多余重订与孤儿订阅；`invalidate()` 丢弃 SID 前先异步 `UNSUBSCRIBE`，消除每次 SOAP 瞬态失败在服务端留下的孤儿订阅；旧 NOTIFY 监听线程 `finally` 只清理本线程持有的 socket / 组播锁，快速 stop/start 不再清掉新监听器状态。
- **真机验证（2026-12-26，`192.168.0.104`）**：build 120 部署后订阅 299s、事件触发入库、快速 stop/start 单监听线程无孤儿订阅、服务稳定运行；`stop()` 主线程不阻塞由本地时序脚手架等价覆盖。

### 🖥️ 真机验证 / 已知说明
- 真机 `192.168.0.104` 全链路通过：订阅 299s → 事件触发 `NEW` → 自动下载完成 → 到期前 54s 续订成功；14 路由全 200、徽标 `build 119`、记录数不丢、`/api/resetmobile` 后设备侧手机包 md5 与本地一致。
- 本机主动 M-SEARCH 在电视果上拿不到自己的回复（服务不回本机源地址），故**被动 NOTIFY + 端口探测**才是主路径。
- 手机包随本版统一重建（1.8 / 17），**需重新扫码安装**（第 19 次，`http://<电视果IP>:18090/mobile.apk`）。

## 1.7 — 2026-12-13

对应内部构建 build 113~117，versionCode=16 / versionName=1.7（TV 与手机统一）。
**来源**：v19 + v20 独立复审共 14 项发现（无 P0/P1）的整改——9 项采纳、3 项部分采纳、1 项（收藏/下载 uuid）经拍板一并落地；P3-8（HLS 按分片数 × 2MB 预检）经复核维持现状，它现在是长片录制的安全垫。**不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，有界线程池 / 统计缓存 / jobs 清理等历次硬禁区全部保持。**

### ⬇️ 下载正确性
- **HEAD 失败不再把完整文件判成 partial**：HEAD 请求被 CDN 拒绝（403/405/超时）时，GET 若拿到 `Content-Length` 且已下满，就清掉 `lenUnknown`——文件正常显示「已保存」，手机端恢复播放 / 转存。
- **加密 / fMP4 流明确拒绝**：master 级 `#EXT-X-SESSION-KEY` 与此前的 `#EXT-X-KEY`、`#EXT-X-MAP`、`#EXT-X-BYTERANGE` 一样直接报错，不再产出不可播放的坏片或十几 GB 假文件。
- **分片下载报真实状态码**：`httpGetText()` 的 404/5xx 不再统一吞成「m3u8 为空」。

### 🗑️ 删除与空间
- **删除与在途下载互斥**：删除 / 批量删除先给在途任务打取消标记，下载线程在下一个读循环退出；发布前再校验记录仍存在，**不会再出现「记录已删、文件却发布成孤儿」**。
- **保护正在写入与正在播放的文件**：清理临时文件时跳过活动 `.part`；空间清理保护在途正式文件（从 `.part` 名推导最终名）、正在被 `/file/` 播放/下载的文件；在途下载对应的记录不会被空间清理顺手删掉。
- **回收隐形占盘**：启动时回收「正式文件仍在、超 24 小时」的 `.old` 备份；低空间第二遍扫描补齐 `isFile` / 当前写入 / 在途文件过滤。
- **删除后重投不再被永久吞掉**：tombstone 只给「当前正在播的 URL」记；播放进度回退（从头重播）自动放行；落盘失败回滚时撤销 tombstone；上限 200 条、过期自动清理；日志改短哈希 + 1 分钟节流。

### 📺 HLS / 页面状态
- **真直播与 VOD 分开标注**：只有无 `#EXT-X-ENDLIST` 的真直播才显示「无限流 / 直播快照 / 还能录约 X 分钟」，普通 m3u8 点播不再冒充无限流。
- **SSE 空闲不扫盘**：数据指纹改用下载目录 mtime，新增 / 删除 / 下载完成仍自动刷新，空闲时不再每秒 `listFiles + stat`（多标签页时最明显）。

### ⭐ 收藏 / 下载安全
- **`/api/favorite`、`/api/download` 支持可选 `uuid`**（与删除同口径）：带 uuid 且与记录不匹配时回 409 `needRefresh`，挡住「删除最大 id 后重启 id 复用，旧页面/旧缓存把收藏或下载打到新记录」。
- 网页主页、收藏页的下载 / 重试 / 收藏链接与手机端收藏请求均已带上 uuid；旧客户端不带 uuid 仍兼容。

### 🛠️ 构建与交付
- **`apk_project/build.sh` 手机包版本闸门**：内嵌 `assets/mobile.apk` 的 `versionCode` 与手机工程 `AndroidManifest.xml` 不一致时直接 `exit 1`（aapt 读不了中文路径，先复制到纯 ASCII 临时名探测）。
- **发布同步闸门从 3 条扩到 5 条**：新增手机包二进制 `cmp` 与手机端源码 `diff -rq`（v19 实测发布副本漏过手机包）。
- **发布物资产名修正**：GitHub asset 实际为 `tvguo-castlist-tv-1.7.zip`（**不带 `v`**），README 已统一。
- **文档控制字符修复**：清掉历史 `\x08` / `\x0B`（曾让公开文本变成「uild / ersionCode」），发版清单加 `grep -rlP '\x08|\x0b'` 检查项。

### 🖥️ 文档
- `docs/00` 现状表刷新到 1.7 / build 117，补记设备部署状态与线上 v1.65 基线。
- `docs/20` 补 build 111 节与 build 113~117 逐节记录；明确 **HLS 产物实际是 MPEG-TS，扩展名 `.mp4` 只是命名兼容**（浏览器 `<video>` 可能无法播放，电视果 DLNA 可播；本轮未改 `Content-Type`）。

### ⚠️ 已知限制 / 发布后需真机点验
- 本轮发布时**设备离线**（adb 拒绝连接），build 111~117 未做真机回归，以下六条需装机后确认：① HEAD=405 源完整下载不再 partial；② 真直播标无限流 / 直播快照、VOD 不标；③ SSE 空闲不扫盘且变更仍刷新；④ 下载中删除不留孤儿；⑤ 低空间清理不动在途与播放中文件；⑥ 删除后 10 分钟内重投 / 从头重播可重新入库。
- **手机包需重新扫码安装**（第 18 次，`http://<电视果IP>:18090/mobile.apk`）。
- HLS 产物仍按 `.mp4` 提供（见上）。

## 1.65 — 2026-12-12

对应内部构建 build 109~110，versionCode=15 / versionName=1.65（TV 与手机统一）。
**来源**：v1.64 之后实战反馈两处小修 + 空间清理口径落地。不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持。

### 🖥️ TV 端 / 网页
- **空间守护删文件连记录一起删**：ensureSpace() 清掉旧视频时同步删除对应投屏记录——历史条数随清理真实下降（「删了就是删了」），被清的条目直接从列表消失（SSE 自动重绘即提醒）；收藏与在途照旧受保护。
- **直链下载状态文字修复**：downloadProgressive 此前全程 msg 停在「准备中…」，每秒上报时现在清为「下载中」。
- **静默路径补诊断日志**：Poller 新片入库但 webServer 为 null、startDownload 因已有任务在下载被拒——此前静默无法排查，现在打 WARN 日志。

### 📱 手机端
手机包随本版统一重建（1.65），可按需扫码重装。

## 1.64 — 2026-12-12

对应内部构建 build 103~108，versionCode=14 / versionName=1.64（TV 与手机统一）。
**来源**：v1.63 之后的 HLS 长直播录制专项整改（用户实战反馈驱动）——进度显示、速度、空间守护、WebDAV 大文件限制说明。不改签名、不加鉴权、写接口仍为 GET + 同源 CSRF 拦截，历次硬禁区全部保持。

### 🖥️ TV 端 / 网页
- **HLS 进度实时上报**：downloadHls() 过程实时写 size / speed / msg——HLS 任务不再停在「准备中 · 0B」，进度文字显示「正在下载 · X.XXGB · XXMB/s」。
- **超时改卡死超时**：连续 5 分钟无数据才放弃，长直播录制不再被 15 分钟墙强杀。
- **「设备可用空间」实时刷新**：/api/jobs 顺带返回 freeBytes/totalBytes，主页 1 秒进度轮询同步刷新统计栏。
- **HLS 无限流标示 + 录时长估算**：进度文字标「· 无限流」（每秒刷新不丢），「还能录约 X 分钟」独立一行（按实时速度 × 可用空间估算）。
- **录制中空间守护（用户提案）**：剩余空间低于 500MB 先删最旧的未收藏历史，仍不够则干净中止并提示——不再写爆磁盘留半截残片；小分区仍按动态预留保系统安全。

### 📦 发布 / 文档
- **WebDAV 4GB 上限说明**：/webdav 说明页补红色警示——超过 4GB 的文件（如长直播 HLS 录制）无法经 Windows WebDAV 拷出（客户端注册表 DWORD 封顶），请用浏览器 /file/<文件名> 直接下载（无大小限制、可断点续传）；开启WebDAV.bat 文案同步更新。

### 📱 手机端
手机包随本版统一重建（1.64），可按需扫码重装。

## 1.63 — 2026-12-12

对应内部构建 `build 99~102`（v14~v17 四轮复审整改），`versionCode=13` / `versionName=1.63`（TV 与手机统一）。
**来源**：v1.62 之后四轮独立复审（v14/v15/v16/v17）共 19 项发现，全部核实属实并整改；无 P0/P1 遗留。不改签名、不加鉴权、写接口仍为 GET + CSRF 拦截，历次复审硬禁区全部保持。

### 🖥️ TV 端 / 网页
- **SSE 回填不再丢搜索输入**：`listBodyHtml()` 拆掉 `<div id="dyn">` 外壳（外壳由 `index.html` 提供，消除重复 id），SSE 回调重建前保存焦点与光标、重建后复原。
- **管理页批量删除 409 汇报**：遇 409 不再静默吞掉已删数量，toast 汇报「已删除 N 个文件、剩余 M 批未执行」后刷新。
- **破缓存号自动递增**：`panel.css` / `panel.js` 的 `?v=` 改服务端注入纯数字 `{{BUILD_NO}}`，每次构建自动变，不再与 build 号脱节、不再渲染出带空格的 URL。
- **状态页不再拉全量记录**：磁盘数字并入 `/api/sysinfo`（`diskStats`，一次目录遍历按需实时计算），状态页 2 秒定时器改为纯本地重绘；`/api/list` 的整库序列化与 147KB 响应从状态页链路彻底消失。
- **目录统计单一实现**：`/api/list`、首页统计栏、数据指纹统一复用 `diskStatsJson()`，删除重复实现，目录扫描从 2 次降为 1 次；`/api/list` 响应结构不变，手机端零影响。

### 📦 发布 / 文档
- **发布副本同步闸门**：`docs/10` §6.1 的三条 `diff -rq`（src + assets/ui + tests）升级为强制闸门，杜绝「按发布副本重编产出第三种包」。
- **文档指针对齐**：`docs/00` / `docs/10` 版本基线、回归清单（13 条）、手机包 md5、线上 Release 信息全部刷新对齐。
- 发布副本 `assets/ui` + `tests/` 入库，`src/` 同步补齐。

### 📱 手机端
零改动（沿用 v1.62 手机包，无需重扫码即可继续使用；新版手机包随本版发布，可按需重装）。

## 1.62 — 2026-12-11

对应内部构建 `build 98`（网页徽标 `build 98`），`versionCode=12` / `versionName=1.62`（TV 与手机统一）。
**来源**：v1.61 之后 build 98 小修——主页列表对「下载失败」「未下载」记录补删除按钮（记录在播放历史里就能删，与手机端口径一致）。不改签名、不加鉴权、写接口仍为 GET + CSRF 拦截，历次复审硬禁区全部保持。

### 🖥️ TV 端 / 网页
- **主页删除按钮补全**：「下载失败」(`error`) 与「未下载」记录此前只有下载/重试，现在补上删除按钮——记录在播放历史里就能删（删记录本身），与手机端口径一致。

## 1.61 — 2026-12-11

对应内部构建 `build 97`（网页徽标 `build 97`），`versionCode=11` / `versionName=1.61`（TV 与手机统一）。
**来源**：v1.6 之后 build 97——v13 三项复审整改 + m3u8 真机端到端回归。不改签名、不加鉴权、写接口仍为 GET + CSRF 拦截，历次复审硬禁区全部保持。

### 📱 手机端
- **大子网扫描修复**（build 97）：`segsFor()` 改为「本机 /24 优先、邻近优先」，`/21`/`/16`/`/8` 不再因封顶 4 段丢掉本机段。
- **探活语义**（build 97）：`probe()` 有 HTTP 响应（任意状态码）即视为可达，旧 TV（无 `/api/jobs`）返回 404 不再触发清缓存；超时做一次有界重试，连续超时才清缓存回退。
- **缓存一致性**（build 97）：`renderFromCache()` 末尾复位 `pendingTab`，避免后续探测成功再切回旧页签。

### 🔧 其他
- `tests/ResolveUrlTest.java` 确认入库（10 用例回归基线）。
- **m3u8 真机端到端回归通过**（build 97 设备实测）：240p media playlist → Poller 入库 → HLS 下载 64 分片 → 合并 22.4MB mp4；AES-128/404 快速失败符合预期；fMP4 已知缺口（重复下载整文件）确认。

## 1.6 — 2026-12-11

对应内部构建 `build 96`（网页徽标 `build 96`），`versionCode=10` / `versionName=1.6`（TV 与手机统一）。
**来源**：v1.5 之后 build 94~96 三批复复审整改（v10 三批 + v11 四项 + v12 四项），不改签名、不加鉴权、写接口仍为 GET + CSRF 拦截，历次复审硬禁区全部保持。

### 🖥️ TV 端 / 网页
- **上传异常处理完善**（build 96）：上传读循环异常与成功路径 close 均守卫式关闭，先写状态（`fail:upload_io` / `fail:io`）再返回 JSON；不再静默停留在旧状态。
- **本机地址选择**（build 94）：`localIp()`/`getLocalIp()` 抽公共 `pickLocalIp()`，优先物理接口 + 私网，跳过 VPN/虚拟网卡；二维码/播放页/WebDAV/通知栏共用。
- **管理页 `fmt()` 统一 KB 口径**（build 94）：小于 1MB 不再显示裸字节。
- **`allocFileName` 落盘失败即中止**（build 94）：不再用未持久化文件名下载。
- **`resolveUrl` 规范化**（build 94）：`new URL(new URL(base), ref)`，正确处理 `../`/`./`/query。
- **`deletefull?id` 签名强制**（build 94）：无/错签名返回 409；旧手机包需升级。

### 📱 手机端
- **多网卡/多前缀扫描**（build 94/96）：跳过 VPN/虚拟网卡；读 `InterfaceAddress` 前缀长度，`/23` 及更大子网补相邻 `/24`，封顶 4 段 + 20s 总时限。
- **旋转缓存**（build 92~96）：旋转用缓存直接渲染、不重新拉数据；探活改 `/api/jobs` 短超时三态（超时不清缓存），失败回退递增代次；手动连接成功也清缓存；`cachedFavs` 按 id 同步。
- **搜索字段修正**（build 89）：`site_id`/`record_date`。
- **关于页四页签 + 搜索状态**（build 89）。
- **删除签名**（build 91）：preview → sig 提交。
- **`/api/list` 瘦身**（build 92）：380KB → 147KB。

### 🔧 其他
- `tests/ResolveUrlTest.java` 纳入仓库（10 用例回归基线）。

## 1.5 — 2026-12-11

对应内部构建 `build 93`（网页徽标 `build 93`），`versionCode=9` / `versionName=1.5`（TV 与手机统一）。
**来源**：v1.41 之后 build 86~93 八批——删除语义三端统一、v9 三批复审整改、bilibili 来源修正、空间不足/局域网投屏策略、resolveUrl 单测、手机删除签名、`/api/list` 瘦身、旋转缓存与位置恢复。不改签名、不加鉴权、写接口仍为 GET + CSRF 拦截，历次复审硬禁区全部保持。

### 🖥️ TV 端 / 网页
- **删除语义三端统一**（build 86）：管理页删除从「只删文件」改为与列表/手机一致——删文件 + 所有指向同一文件的播放历史（级联）；删除前预览条数、提交带签名，签名不一致返回 409；纯文件只删文件；临时文件（`.part`/`.old`）拒绝删除。
- **v9 第 1 批**（build 87）：收藏页透出 `partial` 字段、`favSig` 纳入全部可见字段（截断片禁用播放/下载）；`/file/` 直链拒绝临时文件；软导航离开页 `clearTimeout`；安装状态淘汰构造新对象；`nosniff`/`X-Frame-Options`/`Referrer-Policy` 三项安全响应头；`Store.load` 16MB 上限；收藏/管理页失败自动重试。
- **v9 第 2 批**（build 88）：`ensureSpace` 预留阈值改动态 `min(2GB, max(200MB, total×5%))` 并保护在途下载目标文件；`httpGetText` 2MB 上限；占位标题「(无标题)」可被真实标题替换；uuid 迁移写盘失败显式进入只读。
- **bilibili 来源修正**（build 90）：`detectSite` 增加 bilibili 规则；显示层对 `site_id=other` 且直链含 bilibili 特征的记录显示为 bilibili（不改数据，重新投屏时固化）。
- **空间不足策略**（build 91）：删完未收藏旧片仍不够时**干净中止**并提示，不再硬下留残片；局域网地址（192.168/10/172.16-31/127）的投屏**只记录不下载**，主页记录禁用播放/下载/收藏并提示「局域网 DLNA 连接 · 只记录不下载」。

### 📱 手机端
- **搜索字段修正**（build 89）：搜索改用 `site_id`/`record_date`，站点/日期搜索恢复可用。
- **关于页四页签 + 搜索状态**（build 89）：关于说明改「四个页签」并加搜索说明；搜索页状态栏显示「搜索 N 条」。
- **探测互斥**（build 89）：旋转重建/连点不再并发多轮探测。
- **删除签名**（build 91）：删除改为「先 preview 拿签名 → 确认 → 带签名提交」，签名不一致服务端 409，防误删。
- **`/api/list` 瘦身**（build 92）：去掉手机端不用的 `video_url`/`image_url`，380KB → 147KB，刷新快约 2.6 倍。
- **旋转不重新拉数据 + 位置恢复**（build 92/93）：旋转用缓存直接渲染、不重新请求；滚动位置精确恢复。

### 🔧 其他
- **resolveUrl 单测**（build 91）：10 用例覆盖相对/绝对/query 写法，记录 `../`/`./` 不规范化为基线缺口（真实 m3u8 回归待触发）。

## 1.41 — 2026-12-10

对应内部构建 `build 85`（网页徽标 `build 85`），`versionCode=8` / `versionName=1.41`（TV 与手机统一）。
**来源**：v1.4 之后的四批网页体验修复（build 82 / 83 / 84 / 85），不改签名、不加鉴权、写接口仍为 GET + CSRF 拦截，历次复审硬禁区全部保持。

### 🖥️ TV 端 / 网页
- **下载按钮不再跳 JSON**（build 82）：列表页「下载 / 重试 / 重试补全」原是裸 `<a href="/api/download">`，点击整页导航到 `{"ok":true,"msg":"已开始下载"}` 页面。改为 fetch 拦截（`dlStart`），按钮就地反馈「⏳ 提交中… / ✓ 已开始下载」，SSE 随后重建进度条。
- **统计栏新增「已下载 X条」**（build 83）：主页概览现为 `投屏历史 / 已收藏 / 已下载 / 设备可用空间` 四格；计数口径与「管理 / 已下载文件」页、`/api/files` 一致（下载目录有效文件数），窄屏 2×2 排列。
- **管理页编号修复**（build 83）：原「已下载文件」序号用「排序后行号补零取末两位」，超过 99 会回绕成 00/01 且随排序、增删漂移。现显示播放列表的持久 `#编号`（`/api/files` 按文件名映射记录 id），历史记录已删的文件显示 `#-`；排序不再影响编号。
- **静态资源破缓存**（build 84）：`layout.html` 的 CSS/JS 引用加 `?v=NN` 版本号，避免 `max-age=300` 缓存导致旧版 3 列 CSS 把统计栏第 4 格挤到第二行。
- **收藏列表改卡片流**（build 85）：收藏页原用 `<table>`，与播放列表 / 管理页显示方式不一致。现改为同一套 `.clips/.clip` 卡片结构（收藏时间 / `#编号` / 站点 / 标题 / 状态 / 操作按钮），体积显示对齐 KB 口径；排序与 SSE 自动刷新保留。

### 📱 手机端
- 本版仅随 TV 版统一升版本号（`versionName 1.4 → 1.41` / `versionCode 7 → 8`），功能与 v1.4 手机包一致。**需重新扫码安装（第 11 次）**；若此前用网页上传过手机包，升级后仍要调 `/api/resetmobile` 清掉覆盖包。

### 验证实证（真机 192.168.0.102）
双包编译 `BUILD_OK` + v1/v2/v3 签名；包内 Manifest 字符串池为 `1.41`、无 `1.4`。工作区 `投屏列表.apk` 161080 B / md5 `0dcfd66325a341ab0e0e7d4ee5edbc9c`；手机 `手机版.apk` 45542 B / md5 `a22fe547e59dff2fde2d4997125c425a`（工作区 / TV 包内 / 发布副本三处逐字节一致）。发布副本独立编译 `classes.dex` md5 与工作区相同 `4dc55fe5df91db1b11f9f8f08077cd75`；发布用 APK（发布副本独立签名，keystore 与工作区不同）`tvguo-castlist-tv-v1.41.apk` 161080 B / md5 `43d41c17764a9ee0d1ffa603cb684300`。发布 zip `tvguo-castlist-tv-v1.41.zip` 156191 B / md5 `3d475a270735c6906081316e0cebf132` / sha256 `98851b922f0938a789cd91c0d3ed3c6b6354c7a63cfb41354152274da560fd0c`（扁平 4 文件，两个 bat 均 CRLF）。真机 5 页徽标 `build 85`；收藏页无 `<table>`、卡片结构在位；`/api/resetmobile` 已调。

---

## 1.4 — 2026-12-09

对应内部构建 `build 81`（网页徽标 `build 81`），`versionCode=7` / `versionName=1.4`（TV 与手机统一）。
**来源**：v1.31 之后的三批网页 / 手机端体验改进（build 79 / 80 / 81），不改签名、不加鉴权、写接口仍为 GET + CSRF 拦截，历次复审的硬禁区全部保持。

### 📱 手机端（需重新扫码安装，第 10 次）
- **新增第 4 页签「搜索」**（列表 / 收藏 / 搜索 / 关于）：按 `#编号 / 标题 / 站点 / 日期 / 文件名` 本地过滤全量记录，不新增服务端接口；边输入边过滤、复用列表条目样式（收藏 / 播放 / 下载 / 删除行为一致）；下拉刷新与后台切回会同步重过滤；横竖屏切换恢复搜索词**与列表滚动位置**（与列表 / 收藏同口径，按 id 优先滚回原来那条）。
- **搜索框光标穿线修复**：输入框改透明底 + 独立 2dp 下划线 View，光标完整落在输入区内；最小高度 48dp、上下 10dp 内边距，下划线颜色跟随主题。

### 🖥️ TV 端 / 网页
- **网站图标 = APP 图标**：`res/mipmap-xxxhdpi/ic_launcher.png`（256×256）复制为 `assets/favicon.png`，新增 `/favicon.png` 路由，`/favicon.ico` 由 204 空响应改为返回真实图标；`layout.html` 的 `<link rel="icon">` 覆盖全部 5 页。
- **分页器「📱 到页尾安装手机端」**：跟在「下一页 →」后，点击平滑滚到页尾二维码卡片；**列表末尾「⬆ 回到顶端」**：点击回到顶部。两按钮均用内联 `onclick`（SSE 会整体重建 `#dyn`，锚点 `<a href="#id">` 会被软导航拦截失效）。
- **下载速度改 KB**：`dlFmt()` 改为按 1024 分级，`801781B/s` → `783.0KB/s`；体积 MB/GB 显示不变。

### 验证实证（真机 192.168.0.102）
双包编译 `BUILD_OK` + v1/v2/v3 签名；包内 Manifest 字符串池为 `1.4`、无 `1.31`。TV `投屏列表.apk` 156984 B / md5 `3655e58d012f6188688ad2410021325a`；手机 `手机版.apk` 45542 B / md5 `75a7a13a56614a24b0361886f585c909`（工作区 / TV 包内 / 设备侧 `/mobile.apk` 三处逐字节一致）。发布 zip `tvguo-castlist-tv-v1.4.zip` 154932 B / md5 `1d6a9b0f88a8a9c9c5b71fdecda7ae7d` / sha256 `93104372ad7337243f4ee931a1a70bc958835058ce16a5e430768f991ab52ec2`（扁平 4 文件）。真机徽标 `build 81`；`/api/resetmobile` 已调；14/14 路由 200、CSRF evil Origin 403 / 无 Origin 200、records 301 未丢。dex 特征串 `rot.search.pos/top/id`、`rememberSearchScroll`、`searchUnderline` 各 1 处。

---

## 1.31 — 2026-12-09

对应内部构建 `build 78`（网页徽标 `build 78`），`versionCode=6` / `versionName=1.31`（TV 与手机统一）。
**来源**：v6 两批 9 项 + v7 第 1 批 5 项 + v8 独立复审 3 项，均为逐条源码核实后的低风险加固；不含任何禁区改动（鉴权 / 有界线程池 / 签名 / 并发模型一律保持现状）。

### 📱 手机端（需重新扫码安装，第 8 次）
- **完整性未验证提示（P2-3）**：列表里「没下载」或「服务端标记 `partial`（完整性未验证）」的条目，**📺 播放 / ⬇ 下载到手机**两按钮置灰且不可点；收藏 / 删除不受影响，元信息追加「⚠️完整性未验证」。`tvPlay()` / `downloadToPhone()` 入口另加兜底拦截，防止从收藏页旁路或状态延迟触发。服务端 `/api/files` 对这类文件输出 `partial:true`（只读 jobs 快照，不写 Store、不改发布行为）。

### 🖥️ TV 端
- **二维码显示手机版版本**：「连接手机」标题旁显示「手机版 V1.31」，版本取自 `{{MOBILE_VER}}` token。v8 P3-7 进一步改为**读实际将被下载的包**（`getFilesDir()/mobile.apk` 覆盖包）的 `versionName`，读不到才回退 TV 自身版本——避免上传不同版本号的覆盖包时显示错误。
- **安装状态一致性**：按 `reqId` 查询未命中返回 `unknown` + `expired`（不回退别人的结果）；非终态 30 分钟超时；**v8 P3-1**：超时判断不再排除活跃 `reqId`，广播丢失卡在 `installing` 的条目也能正确过期，容量淘汰时仍保护活跃条目。
- **v8 P3-2**：安装轮询 2 分钟超时给明确提示「请到状态页查看或重新上传」，并与服务端 `unknown`（结果已过期）区分；超时计数移到 timer 开头，请求失败走 catch 时也能正常超时。
- **下载健壮性**：停止服务前检查 `running`，不把半截文件发布为成品；长度未知时标 `partial`、网页显示「完整性未验证」；上传清理只在命中上传分支执行；启动清孤儿 `.part`；`Store.load()` 加耗时日志（真机 50ms / 277 条）。
- **分区 / 保护**：只读错误对外脱敏、`stripScope()` 先剥 IPv6 方括号、`/api/jobs` 逐个 put、状态表 TTL/LRU 淘汰，均为既有安全边界的收尾。

### 验证实证（真机 192.168.0.102）
双包编译 `BUILD_OK` + v1/v2/v3 签名；`aapt dump badging` 双包 `versionCode=6 / versionName=1.31`。TV `投屏列表.apk` 148728 B / md5 `3b6d421a9b7caf612eb9ec17991d2087`；手机 `手机版.apk` 41446 B / `9d42e431…`，三处手机包（工作区 / assets / TV 包内 / 线上 `/mobile.apk`）逐字节一致。14/14 路由 200、5 页 build 78 / 无 `{{}}` / 无 `alert(`、首页「手机版 V1.31」、SSE 首帧、records 277 未丢、CSRF evil Origin 403 / 无 Origin 200、`/api/files` 结构正常。P3-1 的 TTL 判定 JVM 单测 12/12 PASS；线上 status 页内联 JS `node --check` 通过。

---

## 1.3 — 2026-12-08

对应内部构建 `build 73`（网页徽标 `build 73`），`versionCode=5` / `versionName=1.3`（TV 与手机统一）。
**来源**：第五份独立复审（`docs/reviews/v5/58-独立复审-v5.md`（工程根目录），26 项）+ 用户真机实测发现的两处手机端缺陷。逐条核实后落地 8 项低风险加固，并补上第四份复审的漏做项。

### 📱 手机端缺陷修复（用户实测发现）
- **收藏页不刷新**：进收藏页的条件是 `favRecords.isEmpty()`，收藏过一条后每次切到收藏页都不再拉取，显示的永远是第一次的旧快照。改为**每次进收藏页都 `loadFavs()`**，服务端是唯一真相源（只做这一处：不在收藏时预拉，避免重复请求）
- **从其它 App 切回不刷新**：手机端此前**只有 `onCreate`，完全没有 `onResume` / `onPause`**，切后台再回来 Activity 不重建、界面停留在切走那一刻的快照。新增 `onResume()` + `resumedOnce` 标志：冷启动 / 旋转（`onCreate` 已加载）首次跳过，之后每次回前台按当前页签刷新——列表页 `loadData()`、收藏页 `loadFavs()`、关于页 `updateStatus()`
- **回前台时的滚动位置**：新增 `rememberScroll()`，与旋转恢复共用 `pendingListPos/Top/Id` 字段。**当前可见位置在顶端则直接刷新**（不恢复，停在最新一条）；**非顶端则记下 `pos/top/id`**，刷新后按 id 优先滚回原来那条（id 取不到时回退 position），即使刷新期间新增/删除记录也不会整体偏移

### 🛡️ 存储只读可见性（补 1.2.1 漏做项）
- **P2-5 存储状态透出**：`Store` 新增 `isWritable()` / `loadError()`，`/api/list` 增加 `storeWritable` / `storeError` / `storeLoadedCount` 三个字段。存储损坏进入只读模式时，**网页首页显示红色只读横幅**（占位符 `{{RO_BANNER}}` 在 `#dyn` 之外，SSE 局部刷新不会冲掉），**手机端弹一次 Toast**（`sRoWarned` 防下拉刷新反复弹）。此前只读模式完全不可见，用户会以为"收藏成功"但实际没落盘

### 🔒 并发与兼容性加固
- **P2-6 `resumeDone` 加 `volatile`**：主线程写、工作线程读的跨线程可见性问题
- **P2-8 `jobs.compute()` 改 API 21 兼容写法**：`Map.compute()` 是 API 24 才有，minSdk 21 设备上会 `NoSuchMethodError`。改为 `synchronized (jobsLock)` + `containsKey/get/put` 的等效原子实现，语义不变
- **P3-2 Host 白名单的 IPv6 与非法 IP 处理**：原 `host.split(":")[0]` 对 IPv6 会取到 `"["` 导致回环被误挡；`lastIndexOf(':')` 对裸 IPv6 会把地址尾巴当端口。改为 IPv6 感知解析；`looksLikeIpLiteral` 增加 **IPv4 段 0–255 范围校验**，避免 `999.999.999.999` 被当字面量交给 `InetAddress.getByName` 触发 DNS 解析（违背"绝不解析 Host"的约定）。实测 `[::1]:18090` 放行、`999.999.999.999` 拒绝
- **P3-1 安装状态按 reqId 隔离**（轻量兼容层）：新增 `installStatusMap`（`ConcurrentHashMap`，超 32 条裁剪）+ `activeInstallReqId`；`/api/installstatus?reqId=X` 优先返回该 reqId 的条目，无 reqId 时兼容取最新。**手机包上传失败改走独立的 `mobileUploadStatus`**，不再污染 `installStatus`。补齐了四个早期拒绝分支（大小无效 / 上传不完整 / 非 APK / 包名不匹配）的状态上报。局限：静态 Receiver 无法回传 reqId，多次并发上传时结果仍归最后一次
- **P1-3（部分）上传校验**：`/api/installapk` 的 `apkPackageName()` 返回 null 时**直接拒绝**（原代码继续走到签名比对）；新增 `apkVersionCode()` 读取上传包 versionCode 的辅助方法
- **P2-7 上传临时文件清理**：读循环 / 写盘异常与 `installApk` 失败分支均删除临时文件；启动后台迁移时新增 `cleanupStaleUploads()`，清理 `cache/apk_upload/upload-*` 与 `filesDir/mobile-upload-*` 中超 24 小时的残留

### 🌐 前端
- **P3-5 `status.html` 走 `pageFetch`**：`setAdb` / `pollInstall` 改用 `pageFetch(url, statusCtrls)`，与其它页面一致地登记 controller；安装轮询定时器提为全局 `installPollT` 并纳入 `stopStatusPoll`，离开状态页时真正停掉轮询
- **P3-11 静态资源 ETag**：`panel.css` / `panel.js` 等返回 `ETag: "build-73-<长度>-<内容哈希>"`，支持 `If-None-Match` 返回 **304（正文 0 字节）**，配合原有 `Cache-Control: public, max-age=300` 减少重复传输

### 未做（既定禁区 / 结构性风险）
鉴权 / token / 改 POST / 二次确认（P1-1 整条）、有界线程池与统计缓存（P2-2）、读接口 Host 校验（P1-2，技术上可行但边际收益有限且增加误伤面）、`versionCode` 降级拒绝（会造污染包）、真实 reqId 并发上传（需改 PendingIntent extras）、fMP4 `EXT-X-MAP`、TS 容器改名。

### 升级注意
覆盖安装不删记录 / 收藏 / 文件，但会重置 `WRITE_SECURE_SETTINGS`（adb 路需重新 `pm grant`）。手机端需**重新扫码安装**（第 7 次）。**若此前用网页上传过手机包，升级后必须调 `/api/resetmobile` 清掉 `filesDir/mobile.apk` 覆盖包**，否则设备会继续提供旧包（`serveMobileApk()` 优先返回覆盖包，重编 TV 只更新 assets 内置包）。

## 1.2.1 — 2026-12-08

对应内部构建 `build 72`（网页徽标 `build 72`），`versionCode=4` / `versionName=1.2.1`（TV 与手机统一）。
**来源**：第四份独立复审（`docs/reviews/v1/51-独立复审-初版.md`（工程根目录）），P0 1 项 + P1 4 项 + P2 11 项 + P3 若干，逐条核实后落地 16 项。

### 🔴 P0 止血（必须升级）
- **P0-1 `jobPut()` 自我递归**：1.2 引入的 CR-06 同步辅助里 `jobPut()` 内部调用了 `jobPut()` 而非 `job.put()`，第一次写 job 就抛 `StackOverflowError`（继承 `Error`，`catch(Exception)` 兜不住）→ 普通 mp4 下载线程直接死亡、job 永久停在 `downloading`。1.2.1 改为 `job.put()`。**真机实证：id=5 的 168097632 B mp4 从 5% 一路下到 `done/100%`，文件长度与远端 Content-Length 完全一致**。

### P1 高优先级
- **P1-1 空间清理误删在途临时文件**：`ensureSpace()` 原来只排除目标文件与收藏，会把其它任务的 `.part.*`/`.restart`/`.old` 一并删除；续传时若文件在「算 exist」与「打开文件」之间被删，会发布截断文件还报完成。新增 `activePartFiles` 集合 + `isTransientFile()` 双重保护，打开续传文件后复核 `channel.size()==base`，不符即整份重下
- **P1-2 `Store.find()` 返回活对象**：锁在 return 时释放，调用方拿到内部 `JSONObject` 与 Poller 的 `touch/fillMissing` 并发读写。改为返回深拷贝；`allocFileName()` 写回走 `store.setFile()`
- **P1-3（部分）DNS Rebinding 防护**：写接口增加 Host 白名单（只接受本机网卡 IP / localhost + 端口 18090），挡住 `evil.example` 解析到内网 IP 的绕过。**鉴权 / token / 改 POST 未做**（既定禁区）；无 Origin / 无 Host 的手机 App、curl、DLNA、WebDAV 零配置链路照常放行
- **P1-4 Android 6–9 存储权限**： Manifest 声明 `WRITE_EXTERNAL_STORAGE maxSdk=28` 但从未 `requestPermissions`，`downloadLegacy()` 必然 EACCES。新增 API 23–28 运行时申请 + 回调续跑

### P2 中优先级
- **P2-1 HEAD 返回完整正文**：`serveFile`/`sendBytes`/`sendJson` 统一按 `headOnly` 跳过正文（Content-Length 保留）。实测 HEAD 大文件头 265B / 正文 0B
- **P2-2 `startDownload` check-then-act 竞态**：改用 `jobs.putIfAbsent(id, j)` 原子占位，done/error 允许重试替换
- **P2-3 临时文件混入列表/统计**：`filesJson()`/`downloadBytes()`/`fileCount()` 统一过滤 `isTransientFile()`
- **P2-4 WebDAV href 空格变 `+`**：URL **路径**里 `+` 是字面加号，Windows 资源管理器打不开「标题 (2).mp4」。改为 `%20`（实测 16 个空格文件名全部 `%20`、0 个 `+`）
- **P2-5 APK 整包进内存**：外置覆盖包改为流式输出（assets 内置包仅 41KB，保留 readAsset 避免 aapt 压缩导致 `openFd()` 404）
- **P2-6 `Poller.TAG_PATTERNS` HashMap 竞态**：改 `ConcurrentHashMap`（poll 与 resume 两线程共用）
- **P2-7 无元数据每 10 秒 fsync**：同一 URI 且进度连续时不再要求 title/duration 非空，避免持续磨损 eMMC
- **P2-8 WebServer 启停竞态**：`run()` 绑定端口后再查一次 `running`，已停止立即关闭退出
- **P2-9 HLS**：去掉双层 `.part` 孤儿命名；分片失败重试 2 次 + 截断已写字节；校验分片 Content-Type（拒绝 HTML 错误页）。**fMP4 `EXT-X-MAP` 与 TS 存 `.mp4` 未做**（结构性改动）
- **P2-10 手机下载未固定快照**：`downloadToPhone()` 固定 `ApiClient` 并传入两个下载方法
- **P3-3** `status.html` 的上传轮询定时器纳入 `__pageTimers`；**P3-5** APK 安装后删除 500MB 缓存；**P3-12** 探测失败递增代次防晚到回调复活列表

### 未做（既定禁区 / 结构性风险）
鉴权 / token / 改 POST、有界线程池与统计缓存、合并 `save()`、ViewHolder、删 `SettingsLauncherActivity`、强制环境变量口令（会破坏签名兼容）、fMP4 `EXT-X-MAP`、TS 容器改名。

### 升级注意
覆盖安装不删记录 / 收藏 / 文件，但会重置 `WRITE_SECURE_SETTINGS`（adb 路需重新 `pm grant`）。手机端需**重新扫码安装**（第 6 次）。

## 1.2.0 — 2026-12-08

对应内部构建 `build 71`（网页徽标 `build 71`）。以下为自 1.1.0 起的增量。

> **发布状态**：[Release v1.2](https://github.com/hevents/tvguo-castlist/releases/tag/v1.2) **已发布**（tag `v1.2` → `b70f1fc`；asset `847536792` = `tvguo-castlist-tv-v1.2.zip`，135798 B / md5 `d8cc473433c17d946d6964889a7564d7`，内 APK 900238a9…）。TV 版已覆盖安装到设备并通过回归，手机版需重新扫码安装。
>
> **来源**：第三份独立 Code Review（`docs/reviews/v1/50-独立审阅-20261208.md`（工程根目录），20 项）。逐条核实后**接受 13 项、部分接受 3 项、拒绝 4 项**，本节只记录实际落地的改动。

### 修复（按审查编号）

**服务生命周期 / 线程**
- **CR-03 服务销毁未停轮询线程**：`MainService.onDestroy()` 只停 HTTP 服务，从不 `interrupt()` 轮询线程，而 `Poller.run()` 的退出条件只有中断标志。服务被 `stopService` 或 `START_STICKY` 重建后，旧 Poller 仍每 10 秒发 SOAP、持有旧 `WebServer` 引用无法回收，并与新实例共享同一个 `Store` 单例竞争写入；每重建一次累积一个常驻线程。改为销毁时中断 poll / resume 两个线程（resume 线程改为保存引用），`Poller.soap()` 入口先查中断标志。实测连续重启 3 次线程数恒为 4（主线程 + http + poll + resume）
- **CR-07 任务可永久卡在「下载中」**：`startDownload()` 先 `jobs.put(id, j)` 再 `pool.execute(...)`，而 `execute` 在 `try` 之外——线程池已 shutdown（服务停止或与重建竞态）时抛 `RejectedExecutionException` 无人捕获，job 永远停在 `downloading`，前端一直转圈且防重入检查会一直拒绝重试。改为捕获后写入 `error` 态
- **CR-06 job 对象跨线程读写无同步**：`ConcurrentHashMap` 只保证 map 结构安全，值里的 `JSONObject` 内部是普通 `LinkedHashMap`；下载线程每秒写 `size`/`speed`/`progress`/`retry`，HTTP / SSE 线程同时遍历读取。新增 `jobPut()` / `jobSnapshot()` / `jobStatus()` / `jobRetrying()`，写侧全部加锁，读侧一律取快照（SSE 指纹走不分配对象的同步读）

**HTTP 健壮性**
- **CR-12 请求头行数与字节无上限**：旧实现只限单行 16KB，构造大量不同名字的 header 可让 `headers` map 无限增长。新增行数（100）与累计字节（64KB）双上限，超限回 `431`；并补 `drainRequest()` 把剩余请求读空再关闭——否则内核会发 RST，客户端收不到 431（实测 99 行 → 200、101 行 → 431）
- **CR-16 不支持 suffix Range**：`bytes=-500`（取最后 500 字节，播放器探测尾部 moov 时会发）会因 `Long.parseLong("")` 抛异常而回退 200 全量传输，白白浪费带宽。按 RFC 7233 补上；实测返回 `206` + `Content-Range: bytes 12018598-12019097/12019098`
- **CR-02（部分）Origin 校验只比 host**：同 host 不同端口 / 不同协议的页面会被当成同源。改为比较协议 + host + 端口。**放行规则不变**——「既无 `Sec-Fetch-Site` 又无 `Origin`」仍然放行，否则手机 App / curl / DLNA / WebDAV 的零配置链路会全断（审查建议里的另一半明确不采纳）

**数据 / 落盘**
- **CR-05 主题 JSON 未转义**：`themeVarsJson()` 直接 `o.toString()`，是全工程唯一「原样信任存储内容」的输出通道，而它被写进 `<script>window.__themeVars=…</script>`。改为与 `themeVarsCss()` 同一套白名单 + 6 位 hex 过滤，再对 `<` `>` `&` `U+2028` `U+2029` 做 JSON 上下文转义（注意 Java 源码里不能直接写 `\\u003c`，会被 Unicode 转义预处理吃掉）
- **CR-15 迁移时可能让两条记录共用文件名**：`migrateFileFields()` 的 `if (n > 999) break;` 跳出后 `cand` 可能仍是被占用名，紧接着 `taken.add(cand)` 就会写出重复名——正是 M1 要消灭的状态。改为与 `allocFileName()` 一致：序号用尽即跳过该记录（保留无 `file` 字段待下次重试），绝不写重复名
- **CR-18 WebDAV 列出半成品残片**：PROPFIND 会列出 `dlDir` 全部普通文件，`.part.<id>` / `.part.<id>.restart` / `.old` 这些播不了的残片也会被客户端看到并尝试拷贝。新增 `isTransientFile()`（判定规则与 `cleanupPartFiles()` 一致：精确匹配 + 纯数字后缀，绝不用前缀）并在列表中过滤。实测设备上 1 个在途 `.part.164` 已不再出现在 WebDAV
- **CR-20 `fmtSize` 用默认 Locale**：`%.1fKB` 在部分 locale 下小数点是逗号。统一为 `Locale.US`（与手机端 `formatSize` 一致）

**手机端**
- **CR-11 三个写操作未固定设备快照**：`tvPlay` / `toggleFav` / `deleteFull` 在后台 Runnable 里直接读 `api` 字段，与 A09 的快照约定不一致；`deleteFull` 语义最危险——id / uuid 来自旧设备，请求却可能打到重新探测到的新设备。三处均改为提交前 `final ApiClient c = api;`
- **CR-17 在途保存提示单槽位**：`sSavingFile` 是单个静态 `volatile String`，两个并发「下载到手机」会互相覆盖状态提示（下载本身互不影响）。改为线程安全的文件名集合，状态栏可同时显示多个在途任务

**构建脚本**
- **CR-14 签名口令明文**：两个 `build.sh` 的 `-storepass` / `--ks-pass` 硬编码 `123456`。改为 `KS_PASS="${TVGUO_KS_PASS:-123456}"`——**默认值不变，已有 keystore 与签名结果完全不受影响**
- **CR-19 固定临时文件名**：工作区两个 `build.sh` 用固定的 `/tmp/sources.txt` / `/tmp/classlist.txt`，并发构建会互相覆盖。改写到构建目录 `$SRC` 内（每次构建开头整体清掉，无需 `trap rm`——`rm` 会被安全删除机制拦截并告警）。发布副本的两个 `build.sh` 本来就写在 `$SRC` 内，无需改动
- **CR-08 `lastSaveOk` 死代码**：字段与 getter 全工程无任何读取点，但注释称「调用方据此回滚内存」，会误导维护者以为存在两个独立信号。保留字段（供调试），把注释改为如实说明

### 未做（与既定禁区或设计冲突）
- **CR-01 局域网写接口无鉴权**：禁区明确「不加鉴权 / token，写接口保持 GET + CSRF」。按「已知风险接受」处理，README「三条必读」第 2 条已显式记录；`/api/setadb` 等调试能力保留
- **CR-04 无界线程池 + SSE 每秒 O(N) 目录枚举**：禁区明确「不引入有界线程池（v40 变慢主因）、不加统计缓存」。只落地了其中的请求头限制（即 CR-12）
- **CR-09 重复投屏执行两次独立 `save()`**：收益有限（重复投屏时 Poller 大概率在同 URI 分支提前 return），但要重写已验证过的 `fillMissing` / `touch` 回滚逻辑，风险大于收益
- **CR-10 手机端 `getView()` 不复用 `convertView`**：这是刻意设计（换主题时 `notifyDataSetChanged()` 即换色，已真机验证）。改 ViewHolder 属手机端结构性改动，本轮不做
- **CR-13 删除 `SettingsLauncherActivity`**：审查称它「占一个导出面」不准确——Manifest 里是 `android:exported="false"`。它是 v28 绕后台启动限制的现成通道，删除后要恢复 `/api/opensettings` 需重写

### 版本
- TV 版与手机版统一 `versionCode=3` / `versionName="1.2"`
- 覆盖安装属升级，**不删除已有投屏记录 / 收藏 / 已下载文件**（实测记录数 160、文件数 155 前后一致）；但会重置 `WRITE_SECURE_SETTINGS` 授权，装完需重新 `pm grant`

## 1.1.0 — 2026-12-07

对应内部构建 `build 49` ~ `build 70`（网页徽标仍为 `build 70`）。以下为自 1.0.0 起的增量。

> **发布状态**：**已发布**（2026-12-07）—— tag `v1.1`，[Release v1.1](https://github.com/hevents/tvguo-castlist/releases/tag/v1.1) 只附 `tvguo-castlist-tv-v1.1.zip` 与 GitHub 自动生成的源码归档。
>
> **源码一致性修复（`b0ecee0`）**：1.1 发布时漏同步 `Store.java` / `Poller.java` / `MainService.java`，导致从仓库源码编译的包缺少记录 `uuid`（`/api/deletefull` 必然返回 409、无法删除）及 build 49/50/57 的若干修复。已补齐并验证：用本仓库 `build.sh` 编译出的 `classes.dex` 与 v1.1 发布包**逐字节一致**（81964B）。**发布包本身无需重发。**
>
> **Release 整合包已两次换包**：先由修复前 APK 换成含 A02–A09 的 build 70（asset `844686672`），再换成含下述 HHZ.3 三批 + M1 的最新包（asset `845434692`，134072 B）。整合 zip 结构始终为**扁平 4 文件**，未变。

### 稳定性与数据安全（外部审查 A02–A09，commit `db5bcb4`）

> 这一批改动**未改下载文件名规则、未迁移任何旧文件**，属安全网性质；已随 TV 版部署到设备，手机端需重新扫码安装。**已随 Release 重发**（整合 zip 内 APK 已换成含本批修复的版本）。

- **A03 续传完整性**：请求 Range 后必须拿到 `206` 且 `Content-Range` 起点与本地长度吻合；服务器忽略 Range 返回 `200` 时改写独立临时文件、成功后原子替换——不再把「旧片 + 完整新片」拼成一个文件还报「完成」
- **A05 容器头魔数**：从头下载时嗅探前 16 字节，拦住把错误页标成 `video/mp4` 的源站（Content-Type 过滤可被伪造）；无法识别的容器一律放行，不误伤合法源
- **A06 HLS 改名**：二次 `renameTo` 结果必须检查；失败即报错，旧成品要么完整保留、要么被完整替换，不再出现「旧片已删、新片没到位却报完成」
- **A07 HEAD 只读**：写接口的 `HEAD` 请求返回 `405`，不再产生写入副作用（`GET` 仍是写入口，协议不变、不加鉴权）
- **A02 同名安全网**：下载改用带记录 id 的临时文件 + 原子发布，「已完成」快路径只认本记录自己的文件（不再因同名 + 等长把别的影片当成已完成）；`/api/deletefull` 回传 `cascadeCount` / `cascadeTitles`；新增只读 `/api/deletepreview`，删除确认框明确列出将被连带删除的同名记录
- **A04 写盘确认**：`save()` 返回是否真正落盘；`add` / `touch` / `fillMissing` / `setFavorite` 落盘失败即回滚内存，`deleteIds` 失败整体回滚并返回 0；新增 `lastSaveOk()` 取代「全局 revision 前后差值」判定（并发时会把失败误判成成功）
- **A08 手机保存保护**：`ApiClient.download` 校验写入字节数与 `Content-Length`；MediaStore 与 legacy 两条路径都先写独立临时目标，校验通过才发布覆盖，失败时旧副本摘要保持不变
- **A09 请求代次**：手机端 `loadData` / `loadFavs` 固定设备与请求代次，过期结果不再覆盖新结果

### 第二份外部审查修复（HHZ.3，commit `748813f`）

> 审查对象即 `v1.1` 发布代码，附 Android 11 模拟器实测证据。分三批落实，均已随 TV 版部署并重新发包。

**第一批 —— 阻止误删 / 误伤**
- **D1 批量删除删错文件**：`/api/deletebatch` 取 `names` 时 `param()` 已解码一次，逐项又解码一次，而前端已 `encodeURIComponent`。勾选 `A+B.mp4` 实际删掉的是 `A B.mp4`。新增 `rawParam()` 取未解码原值，逐项只解码一次
- **D3 正式影片被当临时文件删掉**：`cleanupPartFiles()` 用 `startsWith(fname + ".part.")` 前缀匹配，`X.mp4.part.extra.mp4` 这类合法影片会被误删。改为精确匹配 `<fname>.part.<纯数字 id>[.restart]`
- **Range 越界返回负长度**：`serveFile()` 未校验 `start > end` / `start >= size`，`bytes=70000-`（文件 65536）会发出 `206` + `Content-Length: -4464`。改为先校验区间，不可满足返回 `416` + `Content-Range: bytes */size`
- **F3 构建脚本可能删掉整个工程**：可移植 `build.sh` 把 `TVGUO_BUILD_DIR` 直接当构建目录整体 `rmtree`，误填项目根即删掉全部源码。改为「只当父目录 + 固定子目录 + `.tvguo_build_marker` 哨兵校验」，四个 `build.sh` 全部加固

**第二批 —— 保护成品 / 写盘**
- **M2 空响应把有效视频换成 0 字节**：远端返回 `204` 时长度未知，走「尽力下载」后 `publishFile()` 把空文件发布成正式文件。改为拒绝 `204`/`205`、空正文抛异常，并在两条发布路径前加 `requireNonEmpty()` 闸门
- **S1 写盘失败后同一投屏不再入库**：`Poller` 在 `store.add()` 之前就更新 `lastUri` / `lastPosSec`，A04 回滚后下次同 URI 同进度直接返回。改为提交成功后才更新；`Store` 新增 `lastAddFailed()` 区分「已存在」与「写盘失败」
- **S3 索引校验不全**：`new JSONArray()` 只解析首个数组（尾随内容被静默忽略），且不校验 `id` / `uuid` 唯一性（同 id 两条会被一次 `deleteIds` 全删）。新增尾随内容检测 + 唯一性校验，异常即置只读保留原件
- **F1 手机覆盖**：`RELATIVE_PATH LIKE 'Movies%'` 会命中其他子目录的同名副本；`cr.update()` 未核对返回行数就删旧条目；legacy 暂存名固定导致并发互踩。改为精确匹配、核对行数、每任务唯一暂存名，并在网络层拒绝 `204` / 0 字节

**第三批 —— 绑定与校验**
- **M3 断点未绑定实体**：续传只校验 `206` 与起点，未带 `If-Range`、未比对 ETag，实体变化时会把两版拼成等长的假文件。改为 HEAD 探测时保存 ETag / Last-Modified，续传带 `If-Range`，`206` 响应 ETag 变化即放弃断点整份重下
- **D2 预览与提交无绑定**：确认期间新增同名记录会使删除集合扩大（实测预览 1 条、提交删 2 条）。新增 `collectCascadeIds()` / `cascadeSig()`，预览回传集合签名，提交时重新计算不一致即 `409` 拒绝；前端预览失败时不再继续删除

### 同名不同片自动另存（M1，commit `97e2bbc`）

> 正式文件此前一律按 `safeFilename(title) + ".mp4"` 落盘，标题同名而 URL 不同的两部片会互相覆盖、静默丢数据。但 **WebDAV 拷贝依赖可读文件名**，不能加 UUID 后缀，故改为「冲突时加序号另存」。

- **① 另存**：记录新增 `file` 字段存**实际落盘文件名**。下载前 `allocFileName()` 分配——目标名未被任何其它记录占用则用原名，已被占用则存 `标题 (2).mp4` / `(3)`…，序号名在磁盘上也不能已存在（避免覆盖手工拷入 / WebDAV 写入的文件）。重试下载沿用记录已有的 `file`，绝不换名。判定用其它记录的 `file` 字段而非内容哈希：`Poller` 本就按 `video_url` 去重，标题同名而 URL 不同必然是两部不同的片
- **③ 标记（被动可见）**：冲突记录打 `conflict=true`，面板状态行显示 `⚠️ 同名另存为 xxx.mp4`，手机端条目显示 `⚠️同名另存`，WebDAV 里也能直接看到 `(2)` 文件。电视端无推送通道、手机端常不在跑，所以不做事前阻塞询问，也**不做「改回覆盖」接口**
- **平滑迁移**：启动时为旧记录补 `file` / `conflict` 字段，**只写字段、不移动不删除任何磁盘文件**，按 id 升序先到先得；`file` 为空时回退老规则，升级瞬间面板不会突然显示「文件不存在」
- **连带收益**：级联删除 / `deletepreview` / `favfile` / 收藏反查 / 列表 / 开机重播 / 手机端播放与下载全部改读 `file` 字段，删除范围回到「真正共享同一个文件」，同名但已另存的记录不再被牵连

> **未做（与既有设计或禁区冲突）**：设备鉴权 / 写接口改 POST、大片库服务端分页、有界线程池与索引。

### 界面
- **UI-4 工程化重构**：6 个页面的 HTML / CSS / JS 从 `WebServer.java` 内联字符串抽到 `apk_project/assets/ui/` 模板 + 公共 `panel.css` / `panel.js`；Java 由 3025 行减到 2243 行；新增 `/ui/panel.css`、`/ui/panel.js` 静态路由，HTML 模板只供内部渲染、不对外暴露
- **外观颜色设置**：右上「🎨 外观」提供 6 套预设 + 自定义主色（自动派生其余配色），即时预览、取消 / Esc 回滚、保存后所有页面共用、可恢复默认；配色存 TV 端 `SharedPreferences`，服务端变量名白名单 + 6 位 hex 校验防 CSS 注入，`/api/settheme` 纳入 CSRF 写接口
- **主页精简**：移除顶部三行提示（改写进 README「面板使用提示」），改为与收藏页同款的 `<h2>📺 投屏播放列表</h2>`；导出 JSON 移入工具行，三格指标直接顶上
- **播放列表卡片流**：三格指标、搜索、分页开关、行内下载进度、自定义删除确认层、常驻 toast 取代 `alert()`；管理 / 已下载页复用同款卡片流
- **设备状态页**：移除「当前下载任务」区；修复状态页轮询在软导航离开后遗留导致的切换卡顿
- **软导航**：`pageFetch()` + 统一生命周期清理契约；修复 UI-4 把导航高亮提到 head 后读到旧 URL 的回归

### 手机端
- **主题跟随（方案 A）**：TV 为唯一权威；手机端启动 / 下拉刷新时读取 `/api/theme` 并应用，无设置界面、不写主题；内置与 TV 一致的默认墨绿青回退
- **横屏与旋转**：横屏时每条记录把「站点·投屏时间·时长·大小」与四个操作按钮合并为一行（左信息、右按钮），顶部「状态两行 + 剩余空间一行」也合并为同一行；旋转屏幕重建后按记录 id 恢复原来的列表位置与页签，不再跳回列表顶部（数据仍按常规重新拉取）
- 手机包不会自动升级，**升级 1.1 需重新扫码安装**；TV 换色后手机端需下拉刷新或重进 App 才更新

### 发布物
- Release 形态最终精简为 **单个 `tvguo-castlist-tv-v1.1.zip`**（内含 TV APK 与 3 个 BAT / PS1 脚本，**全部扁平放在 zip 根目录、无 `scripts/` 子目录**；不含 `README.md` 与截图），另有 GitHub 自动生成的 `Source code (zip)` / `(tar.gz)`；原先 13 个散装 asset 已全部移除
- 仓库保留 `screenshots/` 6 张 TV 界面截图（空数据展示态、默认墨绿青、内网 IP 已占位），**不随 Release 分发**；整合包内不含 `README.md`，完整说明见仓库 README / CHANGELOG
- **安装说明改为 U 盘优先**：README「快速开始」第 1 节改为把 APK 拷到 U 盘、在电视上用文件管理器安装（最简单、不需要电脑与 USB 调试），装完重启一次由 `BOOT_COMPLETED` 拉起服务；原「准备 ADB + `adb install`」合并为第 2 节「用 ADB 安装（第二种方式）」；`docs/enable-adb.zh-CN.md` 首句同步修正
- **补清 DevEnabler 定位**：ADB / DevEnabler 只服务「电脑 `adb connect`」这条路；面板「设备状态 → 📦 从电脑安装 APK」走 HTTP 上传 + `PackageInstaller`，**不需要 USB 调试**，价值是省掉以后升级 / 装其它 APK 时「拷 U 盘 → 插电视果」这步；同时明确「装完不会自己执行、必须重启一次」以及网页覆盖安装会短暂断面板、装完仍需重启
- **安装说明补全**：新增「快速开始」第 3 节「升级 / 装其它 APK（不用 U 盘）」（原 3 打开面板 / 4 装手机版顺延为 4 / 5），「面板使用提示」节补一条 📦 入口提示；第 1 节尾注改为指向第 3 节避免重复

### 版本
- TV 版与手机版统一 `versionCode=2` / `versionName="1.1"`
- 覆盖安装属于升级，**不删除已有投屏记录 / 收藏 / 已下载文件**；但会重置 `WRITE_SECURE_SETTINGS` 授权，装完需重新 `pm grant`

已知限制见 [README](README.md#已知限制--known-issues)。

## 1.0.0 — 2026-12-06

首个公开版本，对应内部构建 `build 48`。相较于此前的 v16 预览版为整体重写。

### 功能
- 自动抓取本机 DLNA（`127.0.0.1:39620`）投屏直链并入库、去重、后台下载；支持 HTTP(S) 断点续传与 HLS(m3u8) 分片合并
- 局域网 Web 面板：播放列表、设备状态、文件管理、收藏、WebDAV 使用说明；SSE 实时推送，数据指纹变化才重绘
- 收藏与排序（日期 / 名称 / 大小，正倒序方向切换）、批量删除、存储空间进度条
- 开机自启 + 前台服务；可选开机自动重播
- 电脑浏览器流式播放（`Range`）/ 投回电视果系统播放器
- WebDAV 只读访问下载目录
- **手机版 App 内置分发**：装好 TV 版后扫主页页尾二维码安装；版本随 TV 版统一为 1.0，不单独发版
- 自定义 launcher 图标（紫色「播放列表」）

### 安全
- 写接口 CSRF 防护：跨站 `Origin` / `Sec-Fetch-Site` 返回 403；**不带 Origin 的手机 App / DLNA 请求放行**
- HTML 输出转义、JSON 字符串用 `JSONObject.quote()` 转义
- `android:allowBackup="false"`

### 性能
- SSE 指纹 O(1)：`Store.revision()` 版本号取代每秒全量序列化
- 页面隐藏时暂停轮询；正则预编译；HTTP 日期格式化静态化

### 版本
- TV 版与手机版统一 `versionCode=1` / `versionName="1.0"`
- 网页徽标由 `vNN` 改为 `build 48`，避免把内部构建号误读成产品版本

已知限制见 [README](README.md#已知限制--known-issues)。

> AI生成
