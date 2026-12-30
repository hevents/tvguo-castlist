@echo off
chcp 936 >nul
title 电视果6 面板启动器
echo ==================================================
echo   在局域网中查找电视果6，并打开网页管理面板
echo ==================================================
echo.
echo 无需管理员权限，不改 hosts，不依赖 Python。
echo 找不到时可手动指定 IP：tvguo-open_panel.ps1 -Ip 192.168.x.x
echo.
echo 如需在资源管理器里浏览电视果的下载目录（WebDAV），
echo 请以管理员身份运行一次「电视果6-开启WebDAV.bat」，
echo 之后在地址栏输入 \\192.168.x.x@18090\DavWWWRoot。
echo.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tvguo-open_panel.ps1"
if errorlevel 2 (
  echo.
  echo [错误] 没找到电视果6 —— 详细过程见上面的输出和日志文件。
  echo        可手动指定 IP：tvguo-open_panel.ps1 -Ip 192.168.x.x
)
echo.
echo 日志文件：%~dp0open_panel.log
pause
