# 电视果收藏批量下载（由电视果 APK 收藏页生成，双击 收藏视频下载.bat 运行）
# 用法：解压后双击 收藏视频下载.bat（或直接运行本脚本）
#   powershell -NoProfile -ExecutionPolicy Bypass -File favpull.ps1 [-Ip 192.168.0.104] [-Port 18090] [-Dir 目录] [-Force] [-Open]
# 说明：只读下载，不删设备文件；默认下载到「脚本所在目录\电视果6收藏视频」

param(
    [string]$Ip = "__IP__",
    [int]$Port = __PORT__,
    [string]$Dir = "",
    [switch]$Force,
    [switch]$Open
)

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch {}
$OutputEncoding = [Text.Encoding]::UTF8

$Root = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
if ([string]::IsNullOrWhiteSpace($Dir)) { $Dir = Join-Path $Root "电视果6收藏视频" }
$LogPath = Join-Path $Root "下载记录.log"
$Base = "http://{0}:{1}" -f $Ip, $Port
$Utf8NoBom = New-Object Text.UTF8Encoding($false)

function Log([string]$m) {
    [IO.File]::AppendAllText($LogPath, ("[{0}] {1}`r`n" -f (Get-Date -Format "yyyy-MM-dd HH:mm:ss"), $m), $Utf8NoBom)
}
function Say([string]$m, [string]$color) {
    if ($color) { Write-Host $m -ForegroundColor $color } else { Write-Host $m }
    Log $m
}
function Mb($n) { return [math]::Round($n / 1MB, 1) }

function Get-WebText([string]$url) {
    $wc = New-Object Net.WebClient
    $wc.Proxy = $null
    $wc.Encoding = [Text.Encoding]::UTF8
    return $wc.DownloadString($url)
}

function Get-RemoteSize([string]$name) {
    try {
        $req = [Net.HttpWebRequest]::Create($Base + "/dav/" + [uri]::EscapeDataString($name))
        $req.Method = "HEAD"
        $req.Proxy = $null
        $req.Timeout = 15000
        $resp = $req.GetResponse()
        $n = [int64]$resp.ContentLength
        $resp.Close()
        return $n
    } catch { return 0 }
}

function Save-One([string]$name, [int64]$want, [int]$idx, [int]$total) {
    $dest = Join-Path $Dir $name
    $part = $dest + ".part"
    if (-not $Force -and (Test-Path $dest)) {
        $len = (Get-Item $dest).Length
        if ($len -eq $want) { return "skip" }
    }
    $have = 0
    if (Test-Path $part) { $have = (Get-Item $part).Length }
    if ($have -gt $want) { Remove-Item $part -Force; $have = 0 }
    $err = $null
    for ($try = 1; $try -le 3; $try++) {
        $fs = $null
        $resp = $null
        try {
            $req = [Net.HttpWebRequest]::Create($Base + "/dav/" + [uri]::EscapeDataString($name))
            $req.Proxy = $null
            $req.Timeout = 30000
            $req.ReadWriteTimeout = 60000
            if ($have -gt 0) { $req.AddRange($have) }
            $resp = $req.GetResponse()
            if ([int]$resp.StatusCode -eq 200) { $have = 0 }
            $mode = [IO.FileMode]::Create
            if ($have -gt 0) { $mode = [IO.FileMode]::Append }
            $fs = [IO.File]::Open($part, $mode)
            $buf = New-Object byte[] 65536
            $got = $have
            $lastPct = -1
            $label = $name
            if ($label.Length -gt 22) { $label = $label.Substring(0, 10) + "…" + $label.Substring($label.Length - 11) }
            while ($true) {
                $n = $resp.GetResponseStream().Read($buf, 0, $buf.Length)
                if ($n -le 0) { break }
                $fs.Write($buf, 0, $n)
                $got += $n
                if ($want -gt 0) { $pct = [int](100 * $got / $want) } else { $pct = 0 }
                if ($pct -ne $lastPct) {
                    [Console]::Write(("`r  [{0}/{1}] {2}  {3,3}%  {4}/{5} MB   " -f $idx, $total, $label, $pct, (Mb $got), (Mb $want)))
                    $lastPct = $pct
                }
            }
            [Console]::WriteLine()
            if ($fs) { $fs.Close(); $fs = $null }
            $resp.Close(); $resp = $null
            if ($got -ne $want) { throw ("大小不符：收到 {0}，应为 {1}" -f $got, $want) }
            Move-Item -Force $part $dest
            return "ok"
        } catch {
            $err = $_.Exception.Message
            if ($fs) { try { $fs.Close() } catch {} }
            if ($resp) { try { $resp.Close() } catch {} }
            if (Test-Path $part) { $have = (Get-Item $part).Length } else { $have = 0 }
            [Console]::WriteLine()
            Say ("  重试 {0}/3：{1}" -f $try, $err) "DarkYellow"
            Start-Sleep -Seconds 2
        }
    }
    return ("fail: " + $err)
}

Say ("电视果收藏批量下载  设备 {0}  目录 {1}" -f $Base, $Dir) "Cyan"
try { New-Item -ItemType Directory -Force -Path $Dir | Out-Null } catch {}

try {
    $raw = Get-WebText ($Base + "/api/favorites")
} catch {
    Say ("连接设备失败：{0}" -f $_.Exception.Message) "Red"
    Say "请确认电视果已开机、面板可访问，或用 -Ip 指定当前 IP。" "Red"
    exit 2
}

$recs = $raw | ConvertFrom-Json
if (-not $recs) { $recs = @() }
if ($recs.Count -eq 0) { Say "收藏为空，无需下载。" "Yellow"; exit 0 }

Say ("收藏共 {0} 条，开始比对…" -f $recs.Count) "Cyan"

$okNew = 0; $okSkip = 0; $fail = 0; $notOnDev = 0
$sumNew = 0L; $t0 = Get-Date
$i = 0
foreach ($r in $recs) {
    $i++
    $name = [string]$r.file
    if ([string]::IsNullOrWhiteSpace($name)) { $name = ([string]$r.title) + ".mp4" }
    if (-not $r.downloaded) {
        $notOnDev++
        Say ("[{0}/{1}] 跳过：设备上尚未下载  {2}" -f $i, $recs.Count, $name) "DarkYellow"
        continue
    }
    $want = [int64]$r.size
    if ($want -le 0) { $want = Get-RemoteSize $name }
    if ($want -le 0) {
        $fail++
        Say ("[{0}/{1}] 失败：取不到远端大小  {2}" -f $i, $recs.Count, $name) "Red"
        continue
    }
    $dest = Join-Path $Dir $name
    if (-not $Force -and (Test-Path $dest) -and ((Get-Item $dest).Length -eq $want)) {
        $okSkip++
        Say ("[{0}/{1}] 跳过：已存在 {2} MB  {3}" -f $i, $recs.Count, (Mb $want), $name) "DarkGray"
        continue
    }
    Say ("[{0}/{1}] 下载 {2} MB  {3}" -f $i, $recs.Count, (Mb $want), $name) "Green"
    $res = Save-One $name $want $i $recs.Count
    if ($res -eq "ok") { $okNew++; $sumNew += $want }
    elseif ($res -eq "skip") { $okSkip++ }
    else { $fail++; Say ("  失败：{0}  {1}" -f $res, $name) "Red" }
}

$dt = (Get-Date) - $t0
Say ""
Say ("完成：新增 {0} 个（{1} MB）/ 跳过 {2} 个 / 失败 {3} 个 / 设备未下载 {4} 个" -f $okNew, (Mb $sumNew), $okSkip, $fail, $notOnDev) "Cyan"
Say ("用时 {0:N0} 秒，目录：{1}" -f $dt.TotalSeconds, $Dir)
if ($fail -gt 0) { Say "有失败项：可直接重新运行本脚本，已下部分会自动续传。" "Yellow" }
if ($Open) { Start-Process explorer.exe $Dir }

if ($fail -gt 0) { exit 1 } else { exit 0 }
