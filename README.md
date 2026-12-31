# 电视果播放列表（TV 版）

> 装在**电视果6**（Android TV 盒子）本机上的无界面 APK：抓取本机 DLNA 投屏视频直链，自动下载保存到电视果本地，并提供局域网 Web 面板查看 / 播放 / 管理。
> 纯 Java + 原生 `ServerSocket` HTTP 服务，无 Gradle、无第三方依赖、无需 root。
> 当前源码版本 **2.7**（`versionCode=26` / `versionName=2.7`，TV 版与手机版统一）；网页右上角的 `build NN` 是**内部构建序号**（当前值以 `apk_project/src/com/tvguo/castlist/WebServer.java` 的 `BUILD_TAG` 常量为准，每次构建自动 +1），不是产品版本。界面预览见 [screenshots/](screenshots/)。
> **当前发布**：线上 [Release v2.7](https://github.com/hevents/tvguo-castlist/releases/tag/v2.7)（asset `tvguo-castlist-tv-2.7.zip`）。**v1.2 含 P0 下载阻断缺陷，请用 1.2.1 以上版本**。

---

## ⚠️ 三条必读

1. **不要点应用图标。** 电视果固件会杀掉带可见 Activity 的第三方 App（实测启动后约 0.2 秒被 `forceStopPackage`）。本 App 靠开机广播 + 前台服务常驻：**U 盘安装后重启一次电视果**即可，ADB 安装则用下面的**显式组件广播**启动；安装完成页也别点「打开」。
2. **18090 端口无鉴权。** 只在可信局域网使用，**不要端口映射到公网、不要暴露到互联网**。写接口有跨站 CSRF 拦截，但没有登录鉴权。
3. **仅自有设备 / 个人学习使用。** 本工具不提供任何视频内容、不绕过 DRM；请遵守当地法律法规及视频版权。

## 发布物

> **当前状态（2026-12-31）**：**线上 = [Release v2.7](https://github.com/hevents/tvguo-castlist/releases/tag/v2.7)**（对应内部构建 build 155~156：build 155 让 **HLS（m3u8）下载完成后自动补上视频时长**（累加 media playlist 的 `#EXTINF`，只在记录时长为空/为 0 时回填，直播快照不补）、build 156 修复**收藏页快速切换排序时旧请求晚到覆盖新排序结果**的问题（v35 独立复审唯一 P4 F12-R，加请求序号守卫）；详见 [CHANGELOG](CHANGELOG.md#27--2026-12-31)）。Release 只提供 `tvguo-castlist-tv-2.7.zip` 与 GitHub 自动生成的源码归档。**v1.2 含 P0 下载阻断缺陷，已由 1.2.1 取代**。下表为当前发布物清单。

| 名称 | 装到哪 / 用途 | 怎么拿 |
|---|---|---|
| **`tvguo-castlist-tv-2.7.zip`** | 首次安装 / 日常使用 | [Release v2.7](https://github.com/hevents/tvguo-castlist/releases/tag/v2.7) **唯一自上传包**：内含 `tvguo-castlist-tv-2.7.apk` 与 5 个 BAT / PS1 脚本（`电视果6-打开面板.bat + tvguo-open_panel.ps1 + 电视果6-开启WebDAV.bat + tvguo-favpull.ps1 + 电视果6-收藏批量下载.bat`），**全部扁平放在根目录、无 `scripts/` 子目录**；不含 `README.md`、不含截图 |
| `tvguo-castlist-tv-2.7.apk` | 电视果（TV 版） | 上述 zip 解压即得（也可按「从源码编译」自行构建） |
| `Source code (zip)` / `Source code (tar.gz)` | 完整源码 | GitHub 按 tag `v2.7` 自动生成，无需手动上传 |
| `screenshots/*.png` | 6 张 TV 界面预览（空数据、默认配色） | 本仓库 [screenshots/](screenshots/)；**不随 Release 分发** |
| 手机版 App | 手机 | **不单独发版**：装好 TV 版后打开面板主页 → 页尾二维码 → 手机扫码安装；版本随 TV 版统一（线上 zip 内为 2.7）；**需重新扫码安装**（不自动升级，第 32 次）；**若此前用网页上传过手机包，升级后要调 `/api/resetmobile` 清掉覆盖包**，否则设备仍提供旧包 |

两者包名与签名均不同（`com.tvguo.castlist` / `com.tvguo.castlist.mobile`），互不冲突。手机端只是查看与控制，**数据全部来自电视果 TV 版**，手机端不保存播放历史，卸载重装无影响。TV 版只是局域网文件服务器，Android 不能跨设备装 App——是手机把 APK 下载下来由手机自己的安装器安装。

## 快速开始

> **首次安装**两种方式任选其一：**U 盘拷到电视上装最省事**（不用电脑、不用开 USB 调试）；ADB 适合要抓日志、用命令覆盖升级，或 U 盘装完没自动起来的情况。两种装法都**不要点应用图标**，安装完成页也别点「打开」；装完都要**重启一次电视果**，让 `BOOT_COMPLETED` 开机广播拉起服务。
>
> **装好之后就不用再插 U 盘了**：升级本 App 或装其它 APK，直接在面板「设备状态 → 📦 从电脑安装 APK」上传即可（第 3 节），走 HTTP + `PackageInstaller`，**不需要 adb / USB 调试 / DevEnabler**。

### 1. U 盘安装 TV 版（最简单，推荐）

1. 从 [Releases](https://github.com/hevents/tvguo-castlist/releases) 下载 `tvguo-castlist-tv-2.7.zip` 并解压，把里面的 `tvguo-castlist-tv-2.7.apk` 拷到 U 盘（FAT32 / exFAT 均可）。
2. U 盘插到电视果 USB 口，电视果会提示浏览 U 盘；在**文件管理器 / 媒体中心 / 本地文件**里找到 U 盘里的 APK，选中安装。
3. 首次若提示「未知来源 / 禁止安装未知应用」，在弹窗里允许该来源后重试（只需一次）。
4. 安装完成点 **「完成」**，**不要点「打开」** —— 点图标会启动带界面的 Activity，会被电视果固件约 0.2 秒后 `forceStopPackage`（见「三条必读」第 1 条）。
5. **重启一次电视果**：本 App 靠 `BOOT_COMPLETED` 开机广播拉起前台服务，**装完不会自己执行**，重启后面板即可访问，全程不需要电脑、不需要 adb。

> 纯 U 盘方式没有 adb，无法执行 `pm grant`，因此状态页「⚡ 一键开 USB 调试」在纯 U 盘安装下不可用；需要它时按方式二做一次授权即可，不影响面板 / 投屏 / 下载 / 开机自启等日常功能。若重启后 `http://<电视果IP>:18090/` 打不开，改用方式二补一次显式组件广播即可。
>
> **以后升级不用再插 U 盘**：面板起来后可在网页上传新版，具体操作见「快速开始」第 3 节；已有投屏记录 / 收藏 / 已下载文件都不会丢。

### 2. 用 ADB 安装 TV 版（第二种方式）

#### 2.1 准备 ADB（仅首次）

**电脑用 `adb` 装 APK / 抓日志 / 补显式广播**才需要电视果先打开 USB / 网络调试；**网页上传装 APK 走 HTTP，不需要 ADB**（见第 3 节）：

```
adb connect <电视果IP>:5555
adb devices
```

**电视果6 特别注意**：原生设置里**没有可连点 7 次的「版本号」入口**，不能靠翻菜单进开发者选项。首次需借助开源工具 [android-tv-developer-enabler](https://github.com/BuddhaYi/android-tv-developer-enabler)（MIT）的**按钮 5「打开关于手机/设备」**直达隐藏的关于页，再连点版本号 7 次；详见 [docs/enable-adb.zh-CN.md](docs/enable-adb.zh-CN.md)。连点 7 次只需一次，重启失效的是 ADB 开关和 5555 端口。本 App 状态页提供「一键开 USB 调试」（需先 `pm grant com.tvguo.castlist android.permission.WRITE_SECURE_SETTINGS`，**每次覆盖安装 APK 后都要重新授权**），之后重启无需再进 DevEnabler。日常投屏 / 下载 / 自启不依赖 adb。**DevEnabler 只服务于「电脑 `adb connect`」这一条路**：不开 USB 调试、不装 DevEnabler，U 盘安装和面板「从电脑安装 APK」上传安装都照常可用，只是少了命令行升级 / 抓日志这条通道。

#### 2.2 安装并启动

下载 `tvguo-castlist-tv-2.7.zip` 解压，取出 `tvguo-castlist-tv-2.7.apk` 后：

```
adb install -r tvguo-castlist-tv-2.7.apk
adb shell pm grant com.tvguo.castlist android.permission.WRITE_SECURE_SETTINGS
adb shell am broadcast -a com.tvguo.castlist.START -n com.tvguo.castlist/.BootReceiver
```

> **广播必须带 `-n` 显式指定组件**：隐式广播会被系统拦截；`am start .MainActivity` 反而会触发固件清理。覆盖安装会杀掉正在跑的服务，装完补一次广播即可。覆盖安装属于升级，**不会删除已有投屏记录 / 收藏 / 已下载文件**，但会重置 `WRITE_SECURE_SETTINGS` 授权，**每次覆盖安装后都要重新 `pm grant`**（命令里已包含）。

### 3. 升级 / 装其它 APK（不用 U 盘）

只要面板能打开，**以后就不用再插 U 盘**：进「设备状态 → 📦 从电脑安装 APK」，选电脑上的 `.apk` 上传，电视果会自己装。

- 这条路走 **HTTP 上传 + `PackageInstaller`**，**不需要 adb / USB 调试 / DevEnabler**；同包名同签名覆盖免确认，装其它包名会弹系统确认框，用遥控器点「安装」。
- **覆盖安装本 App 会杀掉正在跑的服务、面板短暂断开，装完仍需重启一次电视果**（或按第 2 节补一次显式广播）；装完不会自己执行，原因见「三条必读」第 1 条。
- 升级属于覆盖安装，**已有投屏记录 / 收藏 / 已下载文件都不会丢**；但会重置 `WRITE_SECURE_SETTINGS` 授权，需要「一键开 USB 调试」时按第 2 节重新 `pm grant`。

### 4. 打开面板

**Windows（推荐，不用记 IP）**：双击 `scripts/电视果6-打开面板.bat` —— 按「上次地址缓存 → SSDP 广播 → `/24` 扫描」自动探测电视果并打开本页（缓存命中约 0.5 秒，IP 变了也能自动找回），不需要管理员权限、不改 hosts、不依赖 Python。也可手动指定：

```
powershell -ExecutionPolicy Bypass -File scripts\tvguo-open_panel.ps1 -Ip 192.168.x.x
```

或浏览器直接访问 `http://<电视果IP>:18090/`。

> **IP 由路由器 DHCP 分配、经常变化**，不用手动记地址；页面内所有链接都用相对路径，自动跟随当前 host。`adb` 5555 重启后常关，可 `curl 'http://<ip>:18090/api/setadb?on=1'` 恢复。

### 5. 装手机版（可选）

面板主页页尾二维码 / 下载链接 → `tvguo-castlist-mobile.apk`。微信 / 支付宝内置浏览器会拦截 APK，请用系统浏览器或「在浏览器中打开」。

> v35 起网页不再提供「上传覆盖包」入口（后端 `/api/uploadmobile`、`/api/resetmobile` 仍保留）。**升级手机版只有一条路**：改手机版源码 → 跑 `mobile_apk_project/build.sh` → 再跑 `apk_project/build.sh`（TV 版会自动把新包同步进 `assets/mobile.apk`）→ 覆盖安装 TV 版 → 重新扫码。**手机包不会自动升级，1.2 的手机端需重新扫码安装**。

## 面板使用提示

> 前三条原先显示在主页顶部三行（build 70 起从页面移除，集中放在本文档），页面内已改为一个简洁的「📺 投屏播放列表」标题；末尾补充了安装 / 升级的常用入口。

- **📱 需要手机版 App？** 打开面板主页，拉到**页尾二维码**，用手机扫码下载安装。手机与电视果连同一 WiFi，打开后会自动探测播放历史。
- **📁 电脑上打开面板（不用记 IP）** 在电脑上运行 `scripts/电视果6-打开面板.bat`（或 `scripts/tvguo-open_panel.ps1`），脚本按「上次地址缓存 → SSDP 广播 → `/24` 网段扫描」自动探测电视果 IP 并打开本页，每个候选都经 `/api/list` 指纹校验。IP 由路由器 DHCP 分配、经常变化，脚本会自动找回，不用手动记地址；页面内所有链接均为相对路径，会自动跟随当前 host。
- **📁 在电脑上浏览下载目录** 面板里打开「WebDAV 使用说明（只读）」页（`/webdav`），含资源管理器地址、首次配置和 50MB 大文件复制说明；也可运行 `scripts/电视果6-开启WebDAV.bat`（管理员，仅需一次）。访问路径为 `\\<电视果IP>@18090\DavWWWRoot`。
- **📦 升级 / 装其它 APK（不用 U 盘）** 面板「设备状态 → 📦 从电脑安装 APK」选电脑上的 apk 上传即可安装，走 HTTP，不用 adb、不用再插 U 盘；同包名同签名覆盖免确认，装完重启一次电视果（详见「快速开始」第 3 节）。

## 界面预览

> 以下 6 张为 TV 版面板 1.1 的界面截图，统一使用**默认墨绿青**配色与**空数据展示态**（不含真实投屏记录、收藏或文件名，内网 IP 已替换为占位符）。实际使用时指标与列表会随设备数据变化；右上「🎨 外观」可切换配色，手机端会跟随。

| 播放列表 | 收藏列表 |
|---|---|
| <img src="screenshots/01-playlist.png" width="420" alt="播放列表"> | <img src="screenshots/02-favorites.png" width="420" alt="收藏列表"> |

| 管理 / 已下载 | 设备状态 |
|---|---|
| <img src="screenshots/03-manage.png" width="420" alt="管理 / 已下载"> | <img src="screenshots/04-status.png" width="420" alt="设备状态"> |

| WebDAV 说明 | 外观设置 |
|---|---|
| <img src="screenshots/05-webdav.png" width="420" alt="WebDAV 说明"> | <img src="screenshots/06-appearance.png" width="420" alt="外观设置"> |

## 功能

| 功能 | 说明 |
|---|---|
| 投屏自动入库 | 每 10 秒轮询本机 DLNA `GetMediaInfo` / `GetPositionInfo`，抓到新 `video_url` 即写记录 |
| 自动下载 | 新片入库后台立即下载；HTTP(S) 断点续传 + HLS(m3u8) 分片合并 |
| 空间保护 | 下载前检查可用空间，低于 2GB 预留阈值时按 LRU 删最旧文件 |
| 去重 | 按完整 `video_url` 去重，同一 URL 重复投屏只更新时间并置顶 |
| 开机自启 | `BOOT_COMPLETED` + 多重 action 兜底拉起前台服务 |
| 开机自动重播（可关） | 重启后把最近一个已完整下载的视频从头投回电视果播放 |
| Web 面板 | 列表 / 状态 / 管理 / 收藏 / WebDAV 说明；SSE 推送，数据变化才重绘 |
| 播放 | 浏览器流式播放（`/file/?inline=1`，支持 `Range`）；或投回电视果系统播放器 |
| 收藏 / 排序 / 批量删 | 收藏页与管理页支持日期 / 名称 / 大小排序及正倒序切换 |
| WebDAV | 只读访问下载目录（配置说明见 `/webdav`） |
| **网页上传安装 APK** | 设备状态页「📦 从电脑安装 APK」选电脑上的 apk 上传，`PackageInstaller` 安装，省掉「拷 U 盘 → 插电视果」；同包名同签名覆盖免确认，装其它包名弹系统确认框。走 HTTP，不依赖 adb |
| **外观配色（1.1 新增）** | 面板右上「🎨 外观」：6 套预设 + 自定义主色（自动派生其余配色），保存在电视果本机、所有页面共用，可恢复默认 |
| **手机端配色跟随（1.1 新增）** | 手机版启动 / 下拉刷新时读取 TV 端主题并应用；TV 是唯一权威，手机端无设置界面、不写主题 |

## Web 接口

端口 `18090`，绑定 `0.0.0.0`。

### 页面

| 路径 | 作用 |
|---|---|
| `GET /` | 播放列表主页（页尾二维码卡片） |
| `GET /status` | 设备状态：CPU / 内存 / 存储 / 调试状态 / **网页上传安装 APK** |
| `GET /manage` | 文件管理：存储条、排序、批量删除 |
| `GET /favorites` | 收藏页（排序方向切换） |
| `GET /webdav` | WebDAV 使用说明（资源管理器地址 / 首次配置 / 大文件复制） |
| `GET /downloads` | 302 跳转到 `/manage`（v24 起） |
| `GET /play/<name>` | 浏览器边下边放页面 |
| `GET /file/<name>` | 文件下载 / 播放，支持 `Range` |
| `GET /dav/<name>` | WebDAV 只读 |
| `GET /mobile.apk` | 手机版 APK 下载（优先外置覆盖包，否则内置 `assets/mobile.apk`） |
| `GET /qr.js` | 二维码生成库 |
| `GET /ui/panel.css`、`/ui/panel.js` | 面板公共样式与脚本（UI-4 起外置；HTML 模板只供内部渲染，不对外路由） |

### 读接口

| 路径 | 作用 |
|---|---|
| `GET /api/list` | 记录、下载任务、磁盘统计等 JSON |
| `GET /api/favorites?sort=` | 收藏列表（`favdate` / `date` / `name` / `size`） |
| `GET /api/files?sort=` | 已下载文件列表（`date` / `name` / `size`） |
| `GET /api/events` | SSE 事件流，数据指纹变化才推送 |
| `GET /api/export` | 导出原始投屏记录 JSON |
| `GET /api/sysinfo` | 系统信息（CPU / 内存 / 存储） |
| `GET /api/installstatus` | APK 安装状态 |
| `GET /api/theme` | 当前外观配色（14 个 CSS 变量名 → 6 位 hex；未自定义时返回空对象，由 CSS 默认值兜底） |

### 写接口（受 CSRF 保护）

| 路径 | 作用 |
|---|---|
| `GET /api/download?id=N` | 手动触发下载 |
| `GET /api/delete?name=FILE` | 按文件名删除 |
| `GET /api/deletefull?id=&uuid=&sig=` | 级联删除（同文件所有记录 + 文件）；管理页也可用 `?name=&sig=`。`sig` 由 `/api/deletepreview` / `/api/deletebatchpreview` 返回，防「预览后删除范围已变」 |
| `GET /api/deletebatchfull?names=&sig=` | 管理页批量级联删除（`sig` 来自 `/api/deletebatchpreview`） |
| `GET /api/deletebatch?names=` | 旧版仅按名删文件（不动历史），保留给旧页面 / 手工调用 |
| `GET /api/setresume?on=0\|1` | 开关开机自动重播 |
| `GET /api/favorite`、`/api/favfile` | 收藏 / 取消收藏 |
| `GET /api/playontv?name=FILE` | 让电视果播放器播放本地文件 |
| `GET /api/setadb?on=1` | 开启 USB 调试 |
| `GET /api/opensettings` | 打开系统设置 |
| `POST /api/installapk` | 网页上传安装 APK（上传裸 APK 字节 → `PackageInstaller`；走 HTTP，不需要 ADB） |
| `POST /api/uploadmobile` | 覆盖手机版包；`GET /api/resetmobile` 重置（v35 起无 UI，后端保留） |
| `GET /api/settheme?vars=` | 保存外观配色（变量名白名单 + 6 位 hex 校验，防 CSS 注入） |

> **CSRF 规则**：写接口校验 `Origin` / `Sec-Fetch-Site`，跨站请求返回 403；**不带 `Origin` 的请求（手机 App / DLNA / curl）一律放行**，否则手机端无法工作。JSON 上下文用 `JSONObject.quote()` 转义（不用 HTML 转义），`/play/<name>` 的 title 则做 HTML 转义。

## 从源码编译

**环境**：Windows + **Git Bash (MSYS2)** + **JDK 17**（`javac -source 8`）+ **Android SDK**（build-tools `34.0.0`、platform `android-34`）+ **Python 3**。不需要 Gradle / Android Studio。脚本使用 `cygpath` 与 `.exe` 工具，面向 Windows；Linux/macOS 需自行改造。

可用环境变量覆盖：`ANDROID_HOME`（或 `ANDROID_SDK_ROOT`）、`JAVA_HOME`、`TVGUO_BUILD_DIR`、`TVGUO_PYTHON`、`TVGUO_KS_PASS`（签名口令，默认 123456）、`TVGUO_KEYSTORE`、`OUT_DIR`（单编产物重定向，供成套发布脚本使用）。

```bash
# 顺序不能反：TV 版 build.sh 会把手机版产物同步进 assets/mobile.apk
bash mobile_apk_project/build.sh     # -> tvguo-castlist-mobile.apk
bash apk_project/build.sh            # -> tvguo-castlist-tv.apk
```

成套发布（推荐，任意一步失败自动回滚旧产物、不留半截 APK）：

```bash
bash build_all.sh   # 手机版 + TV 版 + 内嵌哈希校验，一次到位
```

**不能**跳过手机版直接编 TV：`apk_project/build.sh` 内建**手机包版本闸门**（`apk_project/_mobile_gate.sh`）——`tvguo-castlist-mobile.apk` 缺失、或其 versionCode 与手机工程 Manifest 不一致时直接失败。仓库预置的 `apk_project/assets/mobile.apk` 只会作为**上一次成功构建**的快照与源码一起保持一致，不再作为「无需手机包就能编 TV」的依据（旧脚本因此会把**旧手机包**静默嵌进新 TV 包，v37 评审 P1-08 已移除）。

**两个已知坑**：
- `aapt2` 是两阶段工具，`link` **没有 `-S` 选项**（那是旧 aapt1 的）。必须先 `aapt2 compile --dir res -o res.zip`，再把 `res.zip` 作为**位置参数**传给 `link`。
- `aapt2 --dir` 与 `-A` 的目录路径**不能含中文**，脚本会把 `res/`、`assets/` 复制到纯 ASCII 的临时构建目录。全不透明 PNG 会被 aapt2 无损优化成 RGB（APK 内 md5 ≠ 源图属正常，别误判改坏）。

**签名密钥**：不随仓库分发，首次编译自动生成 `apk_project/castlist.jks` / `mobile_apk_project/mobile.jks`（已被 `.gitignore` 忽略）。**发布过 Release 后密钥必须保留**——丢了就无法覆盖安装；自行编译的签名与官方 Release 不同，也无法互相覆盖。

## 已知限制 / Known Issues

- **无鉴权**：`0.0.0.0:18090` 仅适用于可信局域网。仓库刻意不加 token（会破坏手机 App / DLNA 免 Origin 调用）。
- **`BootReceiver` 为 `exported=true`**：为保证 adb 无界面启动而保留（uid 校验会破坏静态广播），属已知残留风险。
- **电视果6 原生设置无版本号入口**：只有走 ADB 方式（快速开始第 2 节，电脑 `adb connect`）首次开 USB 调试才必须借助 DevEnabler 按钮 5；**U 盘安装与面板「从电脑安装 APK」网页上传都不需要 ADB / DevEnabler**。
- **WebDAV 复制大文件**报「需管理员权限」是 Windows WebClient 默认 `FileSizeLimitInBytes=50000000`（50MB）所致，需改注册表为 `4294967295` 并重启 WebClient；`scripts/电视果6-开启WebDAV.bat` 已含该步。
- 只抓 DLNA 直链；镜像投屏没有可下载 URL。加密 HLS（`EXT-X-KEY`）不支持。
- 自动重播是**从头播放**，不是卡点续播；重启后播放会话丢失。
- `adb shell` 非 root（`ro.secure=1` / `ro.debuggable=0`）；`persist.adb.tcp.port` 为空，重启后 adb 可能需重新开启，但本 App 服务不依赖 adb。
- 手机端不会自动升级，改动手机包后需重新扫码安装；TV 换色后手机端需下拉刷新或重进 App 才更新。
- **标题同名但内容不同的两部片不会互相覆盖**：新片会另存为 `标题 (2).mp4`（再撞则 `(3)`…），记录上带 `⚠️ 同名另存` 标记。文件名保持可读是为了 WebDAV 拷贝；**没有「改回覆盖」按钮**，想用新片顶掉旧片需手动删除旧文件后重新投屏。
- 主题保存在 TV 端本机 `SharedPreferences`，卸载 TV 版会丢失；手机端不保存任何配色。

## 目录结构

```
.
├── apk_project/                       # TV 版工程
│   ├── AndroidManifest.xml            # versionCode=26 / versionName=2.7
│   ├── build.sh
│   ├── assets/
│   │   ├── ui/                        # 面板 HTML 模板 + 公共 CSS/JS（UI-4 起）
│   │   ├── mobile.apk                 # 内置手机版（随源码分发，网页扫码即装）
│   │   └── qr.js                      # 二维码生成库
│   ├── res/mipmap-xxxhdpi/
│   │   └── ic_launcher.png            # launcher 图标
│   └── src/com/tvguo/castlist/        # Java 源码
├── mobile_apk_project/                # 手机版工程（随仓库开源，不单独发版）
│   ├── AndroidManifest.xml            # versionCode=26 / versionName=2.7
│   ├── build.sh
│   ├── res/mipmap-xxxhdpi/ic_launcher.png
│   └── src/com/tvguo/castlist/mobile/
├── docs/enable-adb.zh-CN.md           # 首次开启 USB 调试
├── scripts/
│   ├── 电视果6-打开面板.bat           # Windows 双击：自动探测 IP 并打开面板（中文界面）
│   ├── tvguo-open_panel.ps1           # 地址自动发现：缓存 → SSDP → /24 扫描
│   └── 电视果6-开启WebDAV.bat          # WebDAV 客户端配置（含 50MB 限制修复，中文界面）
├── screenshots/                       # 6 张 TV 界面预览（空数据、默认配色）
├── CHANGELOG.md
├── LICENSE
└── README.md
```

## 许可

MIT — 见 [LICENSE](LICENSE)。仅供自有设备学习与个人使用；请遵守当地法律法规及视频版权。

> AI生成
