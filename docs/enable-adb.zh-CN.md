# 在 Android TV / 电视果上开启 USB 调试（ADB）

本 App 本身不依赖 adb：最简单的安装方式是把 APK 拷到 U 盘、在电视上直接装（见 README「快速开始」第 1 节）；装好后面板「设备状态 → 📦 从电脑安装 APK」也能直接上传安装，**同样不走 adb**（走 HTTP + `PackageInstaller`），以后升级或装其它 APK 都不用再插 U 盘。adb 只服务于「电脑 `adb connect`」这一条路：抓日志、命令行覆盖升级、`pm grant` 授权与显式广播启动。本文给出打开 USB 调试的两条路径。

## 路径一：常规设置（通用 Android TV；电视果6 不适用）

1. 遥控器打开 **设置 → 关于 / 关于本机**。
2. 找到 **版本号**，用确定键连按 **7 次**，直到提示进入开发者模式。
3. 返回设置，进入新出现的 **开发者选项**。
4. 打开 **USB 调试**（有的 ROM 叫 **ADB 调试 / 网络调试 / 网络 ADB**）。
5. 电脑验证：

```
adb connect <电视IP>:5555
adb devices
```

> **电视果6 实测**：原生设置里找不到「版本号」入口，第 2 步无法完成，请直接走路径二。

## 路径二：DevEnabler（电视果6 的必需前置）

开源项目 [BuddhaYi/android-tv-developer-enabler](https://github.com/BuddhaYi/android-tv-developer-enabler)（MIT）提供一个约 12 KB 的小 APK，包名 `com.gelab.devenab`，界面有 9 个按钮，逐个尝试跳转到隐藏的开发者选项。**电视果6 上不要指望从系统设置菜单翻到版本号；必须用它的按钮 5 直达「关于设备」页。**

```
adb install android-tv-developer-enabler.apk
# 或者把 APK 放 U 盘，用电视上的文件管理器安装
```

在电视应用列表打开 **DevEnabler**，按顺序尝试：

| 按钮 | 说明 |
|---|---|
| 1 | 标准 Intent `ACTION_APPLICATION_DEVELOPMENT_SETTINGS` |
| 2 | 旧 AOSP 类 `com.android.settings.DevelopmentSettings` |
| 3 | 新类 `com.android.settings.development.DevelopmentSettingsActivity` |
| 4 | `SubSettings` + Fragment 通用路径 |
| 5 | 跳到「关于设备」，手动连点版本号 7 次（**电视果6 本机主路径**） |
| 6 | `Settings.Global.putInt(ADB_ENABLED, 1)`，需 `WRITE_SECURE_SETTINGS`，未 root 通常失败 |
| 7 | Shell 命令 `setprop service.adb.tcp.port 5555` + 重启 adbd，需 root/shell 权限 |
| 8 | 打开系统设置根页面，自行查找 |
| 9 | 打开无线和网络设置（部分 ROM 在这里放 ADB 开关） |

按钮 6、7 在未 root 的设备上一般无效；点到开发者选项后，手动打开 USB 调试即可。

> **只需做一次的操作**：连点版本号 7 次会把 `DEVELOPMENT_SETTINGS_ENABLED=1` 持久化，重启后仍保留。每次重启失效的是 `ADB_ENABLED` 与 `service.adb.tcp.port`，所以重启后只需重新打开 USB 调试，不必再次连点 7 次。
>
> **本项目 v28 简化**：App 状态页新增「⚡ 一键开 USB 调试」，先执行一次
> `adb shell pm grant com.tvguo.castlist android.permission.WRITE_SECURE_SETTINGS`，
> 之后每次重启在该页点一下即可恢复 5555，无需再进 DevEnabler 或设置界面。

## 常见问题

- **`adb connect` 报 ConnectionRefused**：adb 没开或 IP 不对；确认同一局域网后重新开启。
- **显示 unauthorized**：到电视上确认「允许 USB 调试？」弹窗。
- **重启后 adb 又失效**：部分固件只在运行时设置 `service.adb.tcp.port`，重启需要重新开一次；本 App 的开机自启服务不受影响。
- **装不上 APK**：在电视设置里允许「安装未知来源应用」。

> DevEnabler 只是用法参考，本项目未修改或内置该 APK；请从上游仓库自行获取。
