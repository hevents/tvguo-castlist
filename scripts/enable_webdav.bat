@echo off
chcp 936 >nul
title Enable WebDAV client for TVGuo download folder
echo ==================================================
echo   Enable Windows WebDAV client (one-time setup)
echo   so you can open TVGuo downloads in Explorer
echo ==================================================
echo.

net session >nul 2>&1
if errorlevel 1 (
  echo [ERROR] Administrator rights required.
  echo Right-click this file - "Run as administrator".
  echo.
  pause
  exit /b 1
)

echo [1/4] Start WebClient service...
sc config WebClient start= demand >nul 2>&1
sc start WebClient >nul 2>&1
if errorlevel 1 (
  echo       WebClient may already be running, continue.
) else (
  echo       WebClient started.
)

echo [2/4] Allow HTTP Basic auth (BasicAuthLevel=2)...
reg add "HKLM\SYSTEM\CurrentControlSet\Services\WebClient\Parameters" /v BasicAuthLevel /t REG_DWORD /d 2 /f >nul 2>&1
if errorlevel 1 (
  echo [ERROR] Failed to write registry.
  pause
  exit /b 1
)
echo       BasicAuthLevel=2 set.

echo [3/4] Lift Windows 50MB WebDAV copy limit (FileSizeLimitInBytes=4294967295)...
reg add "HKLM\SYSTEM\CurrentControlSet\Services\WebClient\Parameters" /v FileSizeLimitInBytes /t REG_DWORD /d 4294967295 /f >nul 2>&1
if errorlevel 1 (
  echo [ERROR] Failed to write registry.
  pause
  exit /b 1
)
echo       Large files (up to ~4GB) can now be copied out.

echo [4/4] Restart WebClient to apply...
net stop WebClient >nul 2>&1
net start WebClient >nul 2>&1
echo       Done.

echo.
echo ==================================================
echo   Now open Explorer and paste this in the address bar:
echo     \\TVGUO-IP@18090\DavWWWRoot
echo   (replace TVGUO-IP with the real TV box IP, see panel home page)
echo.
echo   If it asks for credentials, leave username/password blank
echo   or tick "Save password" and use any values.
echo.
echo   Note: without step 3, copying any file larger than 50MB
echo   fails with a misleading "File Access Denied / administrator" popup.
echo ==================================================
echo.
pause
