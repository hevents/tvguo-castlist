@echo off
chcp 936 >nul
title 电视果6 开启 WebDAV（一次性配置）
echo ==================================================
echo   配置 Windows 的 WebDAV 客户端（只需运行一次）
echo   之后可在资源管理器里直接浏览电视果的下载目录
echo ==================================================
echo.

net session >nul 2>&1
if errorlevel 1 (
  echo [错误] 需要管理员权限。
  echo 请右键本文件，选择「以管理员身份运行」。
  echo.
  pause
  exit /b 1
)

echo [1/4] 启动 WebClient 服务...
sc config WebClient start= demand >nul 2>&1
sc start WebClient >nul 2>&1
if errorlevel 1 (
  echo       WebClient 可能已在运行，继续下一步。
) else (
  echo       WebClient 已启动。
)

echo [2/4] 允许 HTTP 基本认证（BasicAuthLevel=2）...
reg add "HKLM\SYSTEM\CurrentControlSet\Services\WebClient\Parameters" /v BasicAuthLevel /t REG_DWORD /d 2 /f >nul 2>&1
if errorlevel 1 (
  echo [错误] 写注册表失败。
  pause
  exit /b 1
)
echo       BasicAuthLevel=2 已设置。

echo [3/4] 解除复制大于 50MB 文件的限制（FileSizeLimitInBytes=4294967295）...
reg add "HKLM\SYSTEM\CurrentControlSet\Services\WebClient\Parameters" /v FileSizeLimitInBytes /t REG_DWORD /d 4294967295 /f >nul 2>&1
if errorlevel 1 (
  echo [错误] 写注册表失败。
  pause
  exit /b 1
)
echo       现在最大约 4GB 的文件都能直接拖出来，这是 Windows WebDAV 客户端的上限。

echo [4/4] 重启 WebClient 使配置生效...
net stop WebClient >nul 2>&1
net start WebClient >nul 2>&1
if errorlevel 1 (
  echo [错误] WebClient 重启失败 —— 刚才的注册表设置可能没有生效。
  echo        常见原因：服务被组策略禁用，或依赖服务未启动。
  echo        请在管理员 cmd 里执行 sc qc WebClient 与 sc query WebClient 查看状态，
  echo        处理后再运行本文件。
  echo.
  pause
  exit /b 1
)
echo       完成。

echo.
echo ==================================================
echo   现在打开资源管理器，在地址栏输入：
echo     \\电视果IP@18090\DavWWWRoot
echo   （把「电视果IP」换成面板首页显示的当前地址）
echo.
echo   如果提示输入凭据：用户名密码留空即可，
echo   或随便填并勾选「记住我的密码」。
echo.
echo   注意：超过约 4GB 的文件无法经 WebDAV 拷出
echo   （Windows WebDAV 客户端的注册表上限）。
echo   这类文件（如长时间 HLS 录制）请用浏览器直接下载：
echo     http://电视果IP:18090/file/文件名
echo   不限大小、支持断点续传，或用面板「管理」页的下载按钮。
echo ==================================================
echo.
pause
