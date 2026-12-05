# 电视果播放列表（TV 版）

> 装在**电视果6**（Android TV 盒子）本机上的无界面 APK：抓取本机 DLNA 投屏视频直链，自动下载保存到电视果本地，并提供局域网 Web 面板查看 / 播放 / 管理。
> 纯 Java + 原生 `ServerSocket` HTTP 服务，无 Gradle、无第三方依赖、无需 root。
> 当前对外版本 **1.0**（`versionCode=1` / `versionName=1.0`）；网页右上角的 `build 48` 是**内部构建序号**，不是产品版本。

---

## ⚠️ 三条必读

1. **不要点应用图标。** 电视果固件会杀掉带可见 Activity 的第三方 App（实测启动后约 0.2 秒被 `forceStopPackage`）。本 App 靠开机广播 + 前台服务常驻，安装后用下面的**显式组件广播**启动。
2. **18090 端口无鉴权。** 只在可信局域网使用，**不要端口映射到公网、不要暴露到互联网**。写接口有跨站 CSRF 拦截，但没有登录鉴权。
3. **仅自有设备 / 个人学习使用。** 本工具不提供任何视频内容、不绕过 DRM；请遵守当地法律法规及视频版权。

## 发布物

| 名称 | 装到哪 | 怎么拿 |
|---|---|---|
| **`tvguo-castlist-tv-v1.0.apk`** | 电视果（TV 版） | 本仓库 [Releases](https://github.com/hevents/tvguo-castlist/releases) 的**唯一** asset |
| 手机版 App | 手机 | **不单独发版**：装好 TV 版后打开面板主页 → 页尾二维码 → 手机扫码安装；版本随 TV 版统一为 1.0 |

两者包名与签名均不同（`com.tvguo.castlist` / `com.tvguo.castlist.mobile`），互不冲突。手机端只是查看与控制，**数据全部来自电视果 TV 版**，手机端不保存播放历史，卸载重装无影响。TV 版只是局域网文件服务器，Android 不能跨设备装 App——是手机把 APK 下载下来由手机自己的安装器安装。

## 快速开始

### 1. 准备 ADB（仅首次）

安装 APK / 抓日志需要电视果先打开 USB / 网络调试：

```
adb connect <电视果IP>:5555
adb devices
```

**电视果6 特别注意**：原生设置里**没有可连点 7 次的「版本号」入口**，不能靠翻菜单进开发者选项。首次需借助开源工具 [android-tv-developer-enabler](https://github.com/BuddhaYi/android-tv-developer-enabler)（MIT）的**按钮 5「打开关于手机/设备」**直达隐藏的关于页，再连点版本号 7 次；详见 [docs/enable-adb.zh-CN.md](docs/enable-adb.zh-CN.md)。连点 7 次只需一次，重启失效的是 ADB 开关和 5555 端口。本 App 状态页提供「一键开 USB 调试」（需先 `pm grant com.tvguo.castlist android.permission.WRITE_SECURE_SETTINGS`），之后重启无需再进 DevEnabler。日常投屏 / 下载 / 自启不依赖 adb。

### 2. 安装 TV 版

从 [Releases](https://github.com/hevents/tvguo-castlist/releases) 下载 `tvguo-castlist-tv-v1.0.apk`：

```
adb install -r tvguo-castlist-tv-v1.0.apk
adb shell am broadcast -a com.tvguo.castlist.START -n com.tvguo.castlist/.BootReceiver
```

> **广播必须带 `-n` 显式指定组件**：隐式广播会被系统拦截；`am start .MainActivity` 反而会触发固件清理。覆盖安装会杀掉正在跑的服务，装完补一次广播即可。

### 3. 打开面板

**Windows（推荐，不用记 IP）**：双击 `scripts/打开电视果面板.bat` —— SSDP 广播 + `/24` 扫描自动探测电视果并打开本页，不需要管理员权限、不改 hosts、不依赖 Python。也可手动指定：

```
powershell -ExecutionPolicy Bypass -File scripts\open_panel.ps1 -Ip 192.168.x.x
```

或浏览器直接访问 `http://<电视果IP>:18090/`。

> **IP 由路由器 DHCP 分配、经常变化**，不用手动记地址；页面内所有链接都用相对路径，自动跟随当前 host。`adb` 5555 重启后常关，可 `curl 'http://<ip>:18090/api/setadb?on=1'` 恢复。

### 4. 装手机版（可选）

面板主页页尾二维码 / 下载链接 → `tvguo-castlist-mobile.apk`。微信 / 支付宝内置浏览器会拦截 APK，请用系统浏览器或「在浏览器中打开」。

> v35 起网页不再提供「上传覆盖包」入口（后端 `/api/uploadmobile`、`/api/resetmobile` 仍保留）。**升级手机版只有一条路**：改手机版源码 → 跑 `mobile_apk_project/build.sh` → 再跑 `apk_project/build.sh`（TV 版会自动把新包同步进 `assets/mobile.apk`）→ 覆盖安装 TV 版 → 重新扫码。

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

## Web 接口

端口 `18090`，绑定 `0.0.0.0`。

### 页面

| 路径 | 作用 |
|---|---|
| `GET /` | 播放列表主页（页尾二维码卡片） |
| `GET /status` | 设备状态：CPU / 内存 / 存储 / 调试与 APK 安装 / 当前下载任务 |
| `GET /manage` | 文件管理：存储条、排序、批量删除 |
| `GET /favorites` | 收藏页（排序方向切换） |
| `GET /webdav` | WebDAV 使用说明（资源管理器地址 / 首次配置 / 大文件复制） |
| `GET /downloads` | 302 跳转到 `/manage`（v24 起） |
| `GET /play/<name>` | 浏览器边下边放页面 |
| `GET /file/<name>` | 文件下载 / 播放，支持 `Range` |
| `GET /dav/<name>` | WebDAV 只读 |
| `GET /mobile.apk` | 手机版 APK 下载（优先外置覆盖包，否则内置 `assets/mobile.apk`） |
| `GET /qr.js` | 二维码生成库 |

### 读接口

| 路径 | 作用 |
|---|---|
| `GET /api/list` | 记录、下载任务、磁盘统计等 JSON |
| `GET /api/favorites?sort=` | 收藏列表（`favdate` / `name`） |
| `GET /api/files?sort=` | 已下载文件列表（`date` / `name` / `size`） |
| `GET /api/events` | SSE 事件流，数据指纹变化才推送 |
| `GET /api/export` | 导出原始投屏记录 JSON |
| `GET /api/sysinfo` | 系统信息（CPU / 内存 / 存储） |
| `GET /api/installstatus` | APK 安装状态 |

### 写接口（受 CSRF 保护）

| 路径 | 作用 |
|---|---|
| `GET /api/download?id=N` | 手动触发下载 |
| `GET /api/delete?name=FILE` | 按文件名删除 |
| `GET /api/deletefull?title=` | 级联删除（同文件所有记录 + 文件） |
| `GET /api/deletebatch` | 批量删除 |
| `GET /api/setresume?on=0\|1` | 开关开机自动重播 |
| `GET /api/favorite`、`/api/favfile` | 收藏 / 取消收藏 |
| `GET /api/playontv?name=FILE` | 让电视果播放器播放本地文件 |
| `GET /api/setadb?on=1` | 开启 USB 调试 |
| `GET /api/opensettings` | 打开系统设置 |
| `GET /api/installapk` | 网页安装 APK（PackageInstaller） |
| `GET /api/uploadmobile`、`/api/resetmobile` | 覆盖 / 重置手机版包（v35 起无 UI，后端保留） |

> **CSRF 规则**：写接口校验 `Origin` / `Sec-Fetch-Site`，跨站请求返回 403；**不带 `Origin` 的请求（手机 App / DLNA / curl）一律放行**，否则手机端无法工作。JSON 上下文用 `JSONObject.quote()` 转义（不用 HTML 转义），`/play/<name>` 的 title 则做 HTML 转义。

## 从源码编译

**环境**：Windows + **Git Bash (MSYS2)** + **JDK 17**（`javac -source 8`）+ **Android SDK**（build-tools `34.0.0`、platform `android-34`）+ **Python 3**。不需要 Gradle / Android Studio。脚本使用 `cygpath` 与 `.exe` 工具，面向 Windows；Linux/macOS 需自行改造。

可用环境变量覆盖：`ANDROID_HOME`（或 `ANDROID_SDK_ROOT`）、`JAVA_HOME`、`TVGUO_BUILD_DIR`、`TVGUO_PYTHON`、`TVGUO_KEYSTORE`。

```bash
# 顺序不能反：TV 版 build.sh 会把手机版产物同步进 assets/mobile.apk
bash mobile_apk_project/build.sh     # -> tvguo-castlist-mobile.apk
bash apk_project/build.sh            # -> tvguo-castlist-tv.apk
```

若只想编译 TV 版，可跳过手机版——仓库已预置 `apk_project/assets/mobile.apk`（1.0 / 图标 B），二维码开箱可用。

**两个已知坑**：
- `aapt2` 是两阶段工具，`link` **没有 `-S` 选项**（那是旧 aapt1 的）。必须先 `aapt2 compile --dir res -o res.zip`，再把 `res.zip` 作为**位置参数**传给 `link`。
- `aapt2 --dir` 与 `-A` 的目录路径**不能含中文**，脚本会把 `res/`、`assets/` 复制到纯 ASCII 的临时构建目录。全不透明 PNG 会被 aapt2 无损优化成 RGB（APK 内 md5 ≠ 源图属正常，别误判改坏）。

**签名密钥**：不随仓库分发，首次编译自动生成 `apk_project/castlist.jks` / `mobile_apk_project/mobile.jks`（已被 `.gitignore` 忽略）。**发布过 Release 后密钥必须保留**——丢了就无法覆盖安装；自行编译的签名与官方 Release 不同，也无法互相覆盖。

## 已知限制 / Known Issues

- **无鉴权**：`0.0.0.0:18090` 仅适用于可信局域网。仓库刻意不加 token（会破坏手机 App / DLNA 免 Origin 调用）。
- **`BootReceiver` 为 `exported=true`**：为保证 adb 无界面启动而保留（uid 校验会破坏静态广播），属已知残留风险。
- **电视果6 原生设置无版本号入口**，首次开 ADB 必须借助 DevEnabler 按钮 5。
- **WebDAV 复制大文件**报「需管理员权限」是 Windows WebClient 默认 `FileSizeLimitInBytes=50000000`（50MB）所致，需改注册表为 `4294967295` 并重启 WebClient；`scripts/enable_webdav.bat` 已含该步。
- 只抓 DLNA 直链；镜像投屏没有可下载 URL。加密 HLS（`EXT-X-KEY`）不支持。
- 自动重播是**从头播放**，不是卡点续播；重启后播放会话丢失。
- `adb shell` 非 root（`ro.secure=1` / `ro.debuggable=0`）；`persist.adb.tcp.port` 为空，重启后 adb 可能需重新开启，但本 App 服务不依赖 adb。

## 目录结构

```
.
├── apk_project/                       # TV 版工程
│   ├── AndroidManifest.xml
│   ├── build.sh
│   ├── assets/
│   │   ├── mobile.apk                 # 内置手机版（随源码分发，网页扫码即装）
│   │   └── qr.js                      # 二维码生成库
│   ├── res/mipmap-xxxhdpi/
│   │   └── ic_launcher.png            # launcher 图标
│   └── src/com/tvguo/castlist/        # Java 源码
├── mobile_apk_project/                # 手机版工程（随仓库开源，不单独发版）
│   ├── AndroidManifest.xml
│   ├── build.sh
│   ├── res/mipmap-xxxhdpi/ic_launcher.png
│   └── src/com/tvguo/castlist/mobile/
├── docs/enable-adb.zh-CN.md           # 首次开启 USB 调试
├── scripts/
│   ├── 打开电视果面板.bat             # Windows 双击：自动探测 IP 并打开面板
│   ├── open_panel.ps1                 # SSDP 发现 + 端口探测
│   └── enable_webdav.bat              # WebDAV 客户端配置（含 50MB 限制修复）
├── CHANGELOG.md
├── LICENSE
└── README.md
```

## 许可

MIT — 见 [LICENSE](LICENSE)。仅供自有设备学习与个人使用；请遵守当地法律法规及视频版权。
