# 更新日志

本文件只记录**对外发版版本**（`AndroidManifest.xml` 里的 `versionName`）。
网页右上角的 `build NN` 是**内部构建序号**，与产品版本无关，不在此记录。

## 1.1.0 — 2026-12-07

对应内部构建 `build 49` ~ `build 70`（网页徽标仍为 `build 70`）。以下为自 1.0.0 起的增量。

> **发布状态**：**已发布**（2026-12-07）—— tag `v1.1`，[Release v1.1](https://github.com/hevents/tvguo-castlist/releases/tag/v1.1) 只附 `tvguo-castlist-tv-v1.1.zip` 与 GitHub 自动生成的源码归档。
>
> **源码一致性修复（`b0ecee0`）**：1.1 发布时漏同步 `Store.java` / `Poller.java` / `MainService.java`，导致从仓库源码编译的包缺少记录 `uuid`（`/api/deletefull` 必然返回 409、无法删除）及 build 49/50/57 的若干修复。已补齐并验证：用本仓库 `build.sh` 编译出的 `classes.dex` 与 v1.1 发布包**逐字节一致**（81964B）。**发布包本身无需重发。**

### 稳定性与数据安全（外部审查 A02–A09，commit `db5bcb4`）

> 这一批改动**未改下载文件名规则、未迁移任何旧文件**，属安全网性质；已随 TV 版部署到设备，手机端需重新扫码安装。**尚未重发 Release**（Release 仍只有 1.1 的整合 zip）。

- **A03 续传完整性**：请求 Range 后必须拿到 `206` 且 `Content-Range` 起点与本地长度吻合；服务器忽略 Range 返回 `200` 时改写独立临时文件、成功后原子替换——不再把「旧片 + 完整新片」拼成一个文件还报「完成」
- **A05 容器头魔数**：从头下载时嗅探前 16 字节，拦住把错误页标成 `video/mp4` 的源站（Content-Type 过滤可被伪造）；无法识别的容器一律放行，不误伤合法源
- **A06 HLS 改名**：二次 `renameTo` 结果必须检查；失败即报错，旧成品要么完整保留、要么被完整替换，不再出现「旧片已删、新片没到位却报完成」
- **A07 HEAD 只读**：写接口的 `HEAD` 请求返回 `405`，不再产生写入副作用（`GET` 仍是写入口，协议不变、不加鉴权）
- **A02 同名安全网**：下载改用带记录 id 的临时文件 + 原子发布，「已完成」快路径只认本记录自己的文件（不再因同名 + 等长把别的影片当成已完成）；`/api/deletefull` 回传 `cascadeCount` / `cascadeTitles`；新增只读 `/api/deletepreview`，删除确认框明确列出将被连带删除的同名记录
- **A04 写盘确认**：`save()` 返回是否真正落盘；`add` / `touch` / `fillMissing` / `setFavorite` 落盘失败即回滚内存，`deleteIds` 失败整体回滚并返回 0；新增 `lastSaveOk()` 取代「全局 revision 前后差值」判定（并发时会把失败误判成成功）
- **A08 手机保存保护**：`ApiClient.download` 校验写入字节数与 `Content-Length`；MediaStore 与 legacy 两条路径都先写独立临时目标，校验通过才发布覆盖，失败时旧副本摘要保持不变
- **A09 请求代次**：手机端 `loadData` / `loadFavs` 固定设备与请求代次，过期结果不再覆盖新结果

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
