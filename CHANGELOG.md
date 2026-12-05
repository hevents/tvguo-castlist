# 更新日志

本文件只记录**对外发版版本**（`AndroidManifest.xml` 里的 `versionName`）。
网页右上角的 `build NN` 是**内部构建序号**，与产品版本无关，不在此记录。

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
