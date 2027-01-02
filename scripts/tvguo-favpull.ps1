# 电视果收藏批量下载（脚本版，供测试；后续由 APK 收藏页按钮下发）
# 用法：双击 电视果6-收藏批量下载.bat，或
#   powershell -NoProfile -ExecutionPolicy Bypass -File tvguo-favpull.ps1 [-Ip 192.168.0.105] [-Port 18090] [-Dir 目录] [-Force] [-Open]
# 说明：只读下载，不删设备文件；默认下载到「脚本所在目录\电视果6收藏视频」
# 地址自动发现（方案A）：不传 -Ip 时依次尝试
#   上次地址缓存 -> 脚本生成时地址 -> SSDP 广播 -> 扫本机所在网段(18090)
#   每个候选都要过 /api/list 特征校验；找到后写入「上次设备地址.txt」，下次直接命中。
#   -Ip 手动指定时只用该地址，不做自动查找（连不上会直接报错）。

param(
    [string]$Ip = "",
    [int]$Port = 18090,
    [string]$Dir = "",
    [switch]$Force,
    [switch]$Open
)

# 脚本生成时的地址：APK 下发时由服务端替换成生成那一刻的 IP，仅作首个候选（IP 变了会自动重新查找）
$HintIp = "192.168.0.104"

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch {}
$OutputEncoding = [Text.Encoding]::UTF8

$Root = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
if ([string]::IsNullOrWhiteSpace($Dir)) { $Dir = Join-Path $Root "电视果6收藏视频" }
$LogPath = Join-Path $Root "下载记录.log"
$CachePath = Join-Path $Root "上次设备地址.txt"
$MapPath = Join-Path $Root "收藏文件映射.txt"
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
    # 用 HttpWebRequest 代替 WebClient：带 10 秒超时（WebClient 默认约 20 秒以上才失败）
    $req = [Net.HttpWebRequest]::Create($url)
    $req.Proxy = $null
    $req.Timeout = 10000
    $req.ReadWriteTimeout = 15000
    $resp = $req.GetResponse()
    try {
        $sr = New-Object IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
        return $sr.ReadToEnd()
    } finally { try { $resp.Close() } catch {} }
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

# 文件名净化：设备返回的 file / title 一律当作不可信输入。
# 只保留最后一段文件名（丢掉 ../ 与 \ 目录成分），再替换 Windows 非法字符，
# 避免 "..\..\evil.bat" 这类名字沿 .. 逃出下载目录、在用户权限下写出任意文件。
# 口径与手机端 SearchFilter.safeFilename（标题截 80 + 保留扩展名）一致。
# 注意：仓库旧脚本 download_favorites.py 的 win_name() 只替换非法字符、不截断，
#       那是**非产品**的遗留辅助脚本（已于 2026-12-30 归档，不在发布包 / APK / 构建链），口径与本脚本不同。
function Get-SafeFileName([string]$raw) {
    if ($null -eq $raw) { return "" }
    $n = [string]$raw
    if ([string]::IsNullOrWhiteSpace($n)) { return "" }
    # 1) 去掉目录成分（含 ../ 与 /）
    try { $n = [IO.Path]::GetFileName($n) } catch { }
    # 2) 兜底：仍含分隔符或 Windows 非法字符就替换成 _
    $n = $n -replace '[\\/]', '_'
    $n = $n -replace '[:\*?"<>|]', '_'
    # 3) 去掉首尾空白与点（"." / ".." 会被清空）
    $n = $n.Trim().Trim('.')
    if ([string]::IsNullOrWhiteSpace($n)) { return "" }
    # 4) 过长截断：保留扩展名 + 末尾的「 (n)」冲突序号（build 163 / v37 P1-06）。
    #    旧实现只保扩展名：「 (2)」落在截断区被剪掉 → 「标题 (2).mp4」「标题 (3).mp4」
    #    全塌缩成同一个 80 字符名，本地互相覆盖（三部视频只剩一个目标）。
    #    服务端 safeFilename 是「标题截 80 + 拼 .mp4」→ 设备端文件名最长 84 字符，
    #    对完整文件名直接截 80 会把 .mp4 切掉、落地文件没有扩展名、双击打不开。
    if ($n.Length -gt 80) {
        $ext = ""
        try { $ext = [IO.Path]::GetExtension($n) } catch { }
        $stem = $n
        if ($ext -and $ext.Length -lt 12 -and ($n.Length - $ext.Length) -gt 0) {
            $stem = $n.Substring(0, $n.Length - $ext.Length)
        } else {
            $ext = ""
        }
        $suffix = ""
        $m = [regex]::Match($stem, '^(.*?)(\s\(\d{1,4}\))$')
        if ($m.Success -and $m.Groups[1].Value.Length -gt 0) {
            $stem = $m.Groups[1].Value
            $suffix = $m.Groups[2].Value
        }
        $keep = 80 - $ext.Length - $suffix.Length
        if ($keep -lt 1) { $keep = 1 }
        if ($stem.Length -gt $keep) { $stem = $stem.Substring(0, $keep) }
        $n = $stem + $suffix + $ext
    }
    return $n
}

# build 168（v38 P1-06）：持久化「远端名 → 本地文件名」映射。
#   脚本目录旁路文件 收藏文件映射.txt（UTF-8 无 BOM；逐行 TSV：远端名<TAB>字节数<TAB>本地名，
#   `%` / TAB / CR / LF 用 %XX 转义）；跨轮只凭「映射 + 本地长度 == want」跳过，
#   无映射一律视为归属不明（磁盘上有同名同长文件也不复用、不跳过）。
$script:FavMap = @{}       # 远端名小写 -> @{ Remote; Size; Local }
$script:LocalOwner = @{}   # 本地名小写 -> 远端名小写
function ConvertTo-MapField([string]$s) {
    if ($null -eq $s) { return "" }
    return $s.Replace("%", "%25").Replace("`t", "%09").Replace("`r", "%0D").Replace("`n", "%0A")
}
function ConvertFrom-MapField([string]$s) {
    if ($null -eq $s) { return "" }
    return $s.Replace("%0A", "`n").Replace("%0D", "`r").Replace("%09", "`t").Replace("%25", "%")
}
function Save-FavMap {
    try {
        $sb = New-Object Text.StringBuilder
        foreach ($k in @($script:FavMap.Keys | Sort-Object)) {
            $e = $script:FavMap[$k]
            [void]$sb.Append((ConvertTo-MapField ([string]$e.Remote)) + "`t" + $e.Size + "`t" + (ConvertTo-MapField ([string]$e.Local)) + "`n")
        }
        $tmpPath = $MapPath + ".tmp"
        [IO.File]::WriteAllText($tmpPath, $sb.ToString(), $Utf8NoBom)
        Move-Item -LiteralPath $tmpPath -Destination $MapPath -Force -ErrorAction Stop
    } catch {
        try { Say ("  警告：写入收藏文件映射失败（内存继续）：" + $_.Exception.Message) "Yellow" } catch { }
    }
}
function Read-FavMap {
    $script:FavMap = @{}
    $script:LocalOwner = @{}
    if (-not (Test-Path -LiteralPath $MapPath)) { return }
    try {
        $lines = [IO.File]::ReadAllLines($MapPath, [Text.Encoding]::UTF8)
        foreach ($line in $lines) {
            if ([string]::IsNullOrWhiteSpace($line)) { continue }
            $parts = $line.Split("`t")
            if ($parts.Length -lt 3) { continue }
            $remote = ConvertFrom-MapField $parts[0]
            $size = 0L
            if (-not [int64]::TryParse($parts[1], [ref]$size)) { continue }
            $local = ConvertFrom-MapField $parts[2]
            if ([string]::IsNullOrWhiteSpace($remote) -or [string]::IsNullOrWhiteSpace($local)) { continue }
            $local = Get-SafeFileName $local
            if ([string]::IsNullOrWhiteSpace($local)) { continue }
            $key = $remote.ToLowerInvariant()
            $script:FavMap[$key] = @{ Remote = $remote; Size = $size; Local = $local }
            $script:LocalOwner[$local.ToLowerInvariant()] = $key
        }
    } catch {
        try { Say ("  警告：读取收藏文件映射失败（按空映射处理）：" + $_.Exception.Message) "Yellow" } catch { }
        $script:FavMap = @{}
        $script:LocalOwner = @{}
    }
}
function Set-FavMapEntry([string]$remote, [int64]$size, [string]$local) {
    $key = $remote.ToLowerInvariant()
    if ($script:FavMap.ContainsKey($key)) {
        $old = $script:FavMap[$key]
        $oldLocal = ([string]$old.Local).ToLowerInvariant()
        if ($oldLocal -ne $local.ToLowerInvariant() -and $script:LocalOwner.ContainsKey($oldLocal) -and $script:LocalOwner[$oldLocal] -eq $key) {
            $script:LocalOwner.Remove($oldLocal)
        }
    }
    $script:FavMap[$key] = @{ Remote = $remote; Size = $size; Local = $local }
    $script:LocalOwner[$local.ToLowerInvariant()] = $key
    Save-FavMap
}
function Split-LocalName([string]$name) {
    $ext = ""
    try { $ext = [IO.Path]::GetExtension($name) } catch { }
    $stem = $name
    if ($ext -and $ext.Length -lt 12 -and $name.Length -gt $ext.Length) {
        $stem = $name.Substring(0, $name.Length - $ext.Length)
    } else {
        $ext = ""
    }
    # 去掉末尾既有「 (n)」作为分配根，避免出现「标题 (2) (2).mp4」
    $m = [regex]::Match($stem, '^(.*?) \(\d{1,4}\)$')
    if ($m.Success -and $m.Groups[1].Value.Length -gt 0) { $stem = $m.Groups[1].Value }
    return @{ Stem = $stem; Ext = $ext }
}
function Test-LocalNameFree([string]$name) {
    if ([string]::IsNullOrWhiteSpace($name)) { return $false }
    if ($script:LocalOwner.ContainsKey($name.ToLowerInvariant())) { return $false }
    $p = Join-Path $Dir $name
    if (Test-Path -LiteralPath $p) { return $false }
    if (Test-Path -LiteralPath ($p + ".part")) { return $false }
    return $true
}
function Find-FreeLocalName([string]$baseStem, [string]$ext, [int]$startAt) {
    $n = $startAt
    if ($n -lt 1) { $n = 1 }
    while ($n -le 999) {
        if ($n -eq 1) { $cand = $baseStem + $ext } else { $cand = $baseStem + " (" + $n + ")" + $ext }
        if (Test-LocalNameFree $cand) { return $cand }
        $n++
    }
    return ""
}
# 返回 @{ Name = 本地名; Action = "skip"|"overwrite"|"download"|"fail" }
function Resolve-LocalName([string]$remote, [string]$base, [int64]$want) {
    $key = $remote.ToLowerInvariant()
    if ($script:FavMap.ContainsKey($key)) {
        $e = $script:FavMap[$key]
        $ml = [string]$e.Local
        $mp = Join-Path $Dir $ml
        $mlLower = $ml.ToLowerInvariant()
        if ([IO.File]::Exists($mp)) {
            $len = -1L
            try { $len = (Get-Item -LiteralPath $mp).Length } catch { $len = -1L }
            if ($len -eq $want) {
                $script:LocalOwner[$mlLower] = $key
                if (-not $Force) { return @{ Name = $ml; Action = "skip" } }
                return @{ Name = $ml; Action = "overwrite" }
            }
            # 内容已变（长度不同）：不覆盖旧文件，同 stem 分配新名，下载成功后改映射
            $sp = Split-LocalName $ml
            $nn = Find-FreeLocalName $sp.Stem $sp.Ext 2
            if (-not $nn) { return @{ Name = ""; Action = "fail" } }
            return @{ Name = $nn; Action = "download" }
        }
        # 映射名本地不存在：默认复用映射名（同路径 .part 可续传）；被未知文件/目录占用才重新分配
        $occupied = $false
        if ($script:LocalOwner.ContainsKey($mlLower) -and $script:LocalOwner[$mlLower] -ne $key) { $occupied = $true }
        if (Test-Path -LiteralPath $mp) { $occupied = $true }
        if (-not $occupied) { return @{ Name = $ml; Action = "download" } }
        $sp = Split-LocalName $ml
        $nn = Find-FreeLocalName $sp.Stem $sp.Ext 2
        if (-not $nn) { return @{ Name = ""; Action = "fail" } }
        return @{ Name = $nn; Action = "download" }
    }
    # 无映射：归属不明。即便磁盘已有同名同长文件也不跳过、不复用；分配第一个
    # 「未被任何映射占用 且 <cand> 与 <cand>.part 都不存在」的名字。
    $sp = Split-LocalName $base
    $nn = Find-FreeLocalName $sp.Stem $sp.Ext 1
    if (-not $nn) { return @{ Name = ""; Action = "fail" } }
    return @{ Name = $nn; Action = "download" }
}

# ================= 方案A：地址自动发现 =================

# 300ms 快速 TCP 探活：不可达的内网 IP（旧地址）不必等 HTTP 超时，立即淘汰
function Test-PortQuick([string]$ip, [int]$port, [int]$timeoutMs = 300) {
    try {
        $tc = New-Object System.Net.Sockets.TcpClient
        $iar = $tc.BeginConnect($ip, $port, $null, $null)
        $ok = $iar.AsyncWaitHandle.WaitOne($timeoutMs)
        if (-not $ok) { try { $tc.Close() } catch {}; return $false }
        try { $tc.EndConnect($iar) } catch { try { $tc.Close() } catch {}; return $false }
        try { $tc.Close() } catch {}
        return $true
    } catch { return $false }
}

# 设备指纹校验：先快速 TCP 探活，再 GET /api/list 确认 200 且 JSON 里带 "records"
# （手机端同款校验），避免误认同网段其它 18090 服务
function Test-Device([string]$ip, [int]$port, [int]$timeoutMs = 1500) {
    if (-not (Test-PortQuick $ip $port 300)) { return $false }
    try {
        $req = [Net.HttpWebRequest]::Create(("http://{0}:{1}/api/list" -f $ip, $port))
        $req.Proxy = $null
        $req.Timeout = $timeoutMs
        $req.ReadWriteTimeout = $timeoutMs
        $resp = $req.GetResponse()
        try {
            if ([int]$resp.StatusCode -ne 200) { return $false }
            $s = $resp.GetResponseStream()
            $head = New-Object byte[] 8192
            $got = 0
            $buf = New-Object byte[] 65536
            while ($true) {
                $n = $s.Read($buf, 0, $buf.Length)
                if ($n -le 0) { break }
                if ($got -lt $head.Length) {
                    $take = [Math]::Min($n, $head.Length - $got)
                    [Array]::Copy($buf, 0, $head, $got, $take)
                    $got += $take
                }
            }
            $txt = [Text.Encoding]::UTF8.GetString($head, 0, $got)
            return $txt.Contains('"records"')
        } finally { try { $resp.Close() } catch {} }
    } catch { return $false }
}

# SSDP 广播：收到应答后静默 0.7 秒即停；完全没有应答最多等 1.2 秒（不学 open_panel 等满 7 秒）
function Find-BySsdp([int]$port) {
    $udp = New-Object System.Net.Sockets.UdpClient
    $found = New-Object System.Collections.ArrayList
    try {
        $udp.Client.SetSocketOption([System.Net.Sockets.SocketOptionLevel]::Socket,
            [System.Net.Sockets.SocketOptionName]::ReuseAddress, $true)
        $any = New-Object System.Net.IPEndPoint -ArgumentList ([System.Net.IPAddress]::Any), 0
        $udp.Client.Bind($any)
        $udp.Client.ReceiveTimeout = 200
        $req = "M-SEARCH * HTTP/1.1`r`nHOST: 239.255.255.250:1900`r`nMAN: `"ssdp:discover`"`r`nMX: 1`r`nST: ssdp:all`r`n`r`n"
        $b = [Text.Encoding]::ASCII.GetBytes($req)
        $ep = New-Object System.Net.IPEndPoint -ArgumentList ([System.Net.IPAddress]::Parse('239.255.255.250')), 1900
        [void]$udp.Send($b, $b.Length, $ep)
        Start-Sleep -Milliseconds 150
        [void]$udp.Send($b, $b.Length, $ep)
        $t0 = Get-Date
        $lastRx = $t0
        $cands = New-Object System.Collections.ArrayList
        while ($true) {
            $now = Get-Date
            if ($cands.Count -gt 0) {
                if (($now - $lastRx).TotalMilliseconds -ge 700) { break }
            } elseif (($now - $t0).TotalMilliseconds -ge 1200) { break }
            try {
                $remote = New-Object System.Net.IPEndPoint -ArgumentList ([System.Net.IPAddress]::Any), 0
                $data = $udp.Receive([ref]$remote)
                $txt = [Text.Encoding]::UTF8.GetString($data)
                if ($txt -notmatch 'HTTP/1\.1 200') { continue }
                $cand = $null
                if ($txt -match '(?i)LOCATION:\s*http://([0-9]+\.[0-9]+\.[0-9]+\.[0-9]+)') { $cand = $Matches[1] }
                if (-not $cand) { $cand = $remote.Address.ToString() }
                if (-not $cand -or $cand -eq '0.0.0.0') { continue }
                if ($cands -notcontains $cand) { [void]$cands.Add($cand) }
                $lastRx = Get-Date
            } catch { }
        }
        foreach ($c in $cands) {
            if (Test-Device $c $port) { [void]$found.Add($c); break }
        }
    } catch { } finally { try { $udp.Close() } catch {} }
    return @($found)
}

# 本机所有可用的 /24 网段前缀：优先“有默认网关的物理网卡”，虚拟网卡/无网关的排后面
function Get-LocalPrefixes {
    $map = @{}
    try {
        foreach ($ni in [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
            if ($ni.OperationalStatus -ne [System.Net.NetworkInformation.OperationalStatus]::Up) { continue }
            $t = $ni.NetworkInterfaceType
            if ($t -eq [System.Net.NetworkInformation.NetworkInterfaceType]::Loopback) { continue }
            if ($t -eq [System.Net.NetworkInformation.NetworkInterfaceType]::Tunnel) { continue }
            $props = $ni.GetIPProperties()
            $hasGw = ($props.GatewayAddresses.Count -gt 0)
            $isPhys = ($t -eq [System.Net.NetworkInformation.NetworkInterfaceType]::Ethernet) -or ($t -eq [System.Net.NetworkInformation.NetworkInterfaceType]::Wireless80211)
            $rank = 3
            if ($isPhys -and $hasGw) { $rank = 0 } elseif ($hasGw) { $rank = 1 } elseif ($isPhys) { $rank = 2 }
            foreach ($ua in $props.UnicastAddresses) {
                $a = $ua.Address
                if ($a.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork) { continue }
                $ip = $a.ToString()
                if ($ip.StartsWith('127.') -or $ip.StartsWith('169.254.')) { continue }
                $p = $ip.Split('.')
                $pre = $p[0] + '.' + $p[1] + '.' + $p[2] + '.'
                if (-not $map.ContainsKey($pre) -or $rank -lt $map[$pre]) { $map[$pre] = $rank }
            }
        }
    } catch { }
    $out = @($map.Keys | Sort-Object @{ Expression = { $map[$_] } }, @{ Expression = { $_ } })
    return $out
}

# 并发探测一个 /24 网段的 18090 端口：每波 64 个连接（.NET WaitAny 最多 64 个句柄），
# 波内命中立即校验并返回；单波最多等 0.5 秒，整段最多 4 波
function Scan-Prefix([string]$prefix, [int]$port) {
    $deadline = (Get-Date).AddMilliseconds(2200)
    for ($base = 1; $base -le 254; $base += 64) {
        if ((Get-Date) -ge $deadline) { break }
        $items = New-Object System.Collections.ArrayList
        $pend = New-Object System.Collections.Generic.List[System.Threading.WaitHandle]
        $end = [Math]::Min($base + 63, 254)
        for ($i = $base; $i -le $end; $i++) {
            $ip = $prefix + $i
            $c = New-Object System.Net.Sockets.TcpClient
            try {
                $iar = $c.BeginConnect($ip, $port, $null, $null)
                [void]$items.Add(@{ Ip = $ip; C = $c; A = $iar })
                $pend.Add($iar.AsyncWaitHandle)
            } catch { try { $c.Close() } catch {} }
        }
        $hit = $null
        try {
            $waveEnd = (Get-Date).AddMilliseconds(500)
            while ($pend.Count -gt 0) {
                $now = Get-Date
                if ($now -ge $waveEnd -or $now -ge $deadline) { break }
                $waitMs = [int][Math]::Min(100, [Math]::Max(1, ($waveEnd - $now).TotalMilliseconds))
                $idx = [System.Threading.WaitHandle]::WaitAny($pend.ToArray(), $waitMs)
                if ($idx -eq [System.Threading.WaitHandle]::WaitTimeout) { continue }
                $it = $items[$idx]
                $pend.RemoveAt($idx)
                $items.RemoveAt($idx)
                try {
                    $it.C.EndConnect($it.A)
                    try { $it.C.Close() } catch {}
                    if (Test-Device $it.Ip $port) { $hit = $it.Ip; break }
                } catch { try { $it.C.Close() } catch {} }
            }
        } finally {
            foreach ($it in $items) { try { $it.C.Close() } catch {} }
        }
        if ($hit) { return $hit }
    }
    return $null
}

function Read-CacheIp {
    try {
        if (Test-Path -LiteralPath $CachePath) {
            $t = [IO.File]::ReadAllText($CachePath).Trim()
            if ($t -match '^\d{1,3}(\.\d{1,3}){3}$') { return $t }
        }
    } catch { }
    return ""
}

function Save-CacheIp([string]$ip) {
    try {
        if ((Read-CacheIp) -ne $ip) { [IO.File]::WriteAllText($CachePath, $ip, $Utf8NoBom) }
    } catch { }
}

# 按 缓存 -> 生成时地址 -> SSDP -> 扫网段 依次查找；返回 @{ Ip = "..."; From = "..." }，找不到 Ip 为空串
function Resolve-Device {
    $c = Read-CacheIp
    if ($c -ne "") {
        if (Test-Device $c $Port) { return @{ Ip = $c; From = "上次地址缓存" } }
        Say ("  上次地址缓存 {0} 不可达，重新查找…" -f $c) "DarkYellow"
    }
    if (($HintIp -match '^\d{1,3}(\.\d{1,3}){3}$') -and ($HintIp -ne $c)) {
        if (Test-Device $HintIp $Port) { return @{ Ip = $HintIp; From = "脚本生成时地址" } }
        Say ("  脚本生成时地址 {0} 不可达，自动查找…" -f $HintIp) "DarkYellow"
    }
    Say "  SSDP 广播查找…" "DarkGray"
    foreach ($ip in @(Find-BySsdp $Port)) {
        return @{ Ip = $ip; From = "SSDP 广播" }
    }
    foreach ($pre in @(Get-LocalPrefixes)) {
        Say ("  SSDP 无结果，扫描网段 {0}1-254:{1} …" -f $pre, $Port) "DarkGray"
        $ip = Scan-Prefix $pre $Port
        if ($ip) { return @{ Ip = $ip; From = ("网段扫描 {0}0/24" -f $pre) } }
    }
    return @{ Ip = ""; From = "" }
}

# ================= 下载（与旧版一致） =================

# build 163（v37 P1-09）：.part 转正统一走这里——源路径用 -LiteralPath（标题里的 [ ] 等
# 通配符字符不会被当成模式匹配），且必须 Move-Item 成功、目标确实存在、源已消失才返回 $true，
# 失败不会被静默吞掉（旧版 Move-Item 失败后照样 return "ok"，文件其实没落地）。
function Move-Part([string]$part, [string]$dest) {
    try {
        Move-Item -LiteralPath $part -Destination $dest -Force -ErrorAction Stop
        if (-not $?) { return $false }
        return ((Test-Path -LiteralPath $dest) -and (-not (Test-Path -LiteralPath $part)))
    } catch { return $false }
}

# $remote = 设备上的文件名（用于 /dav/ 请求）；$safe = 净化后的本地文件名（用于落盘）
function Save-One([string]$remote, [int64]$want, [int]$idx, [int]$total, [string]$safe) {
    $dest = Join-Path $Dir $safe
    $part = $dest + ".part"
    $have = 0
    if (Test-Path -LiteralPath $part) { $have = (Get-Item -LiteralPath $part).Length }
    if ($have -gt $want) { Remove-Item -LiteralPath $part -Force; $have = 0 }
    # v27 P4-1: .part 已经是完整大小（上次 Move-Item 失败 / 两次运行撞车留下）时直接转正，
    # 不要再带 Range 续传——服务端会回 416，连续 3 次重试全失败，
    # 用户重跑脚本还是同一条路径，只能手工删 .part 才能恢复。
    if ($have -gt 0 -and $want -gt 0 -and $have -eq $want) {
        if (Move-Part $part $dest) { return "ok" }
    }
    $err = $null
    for ($try = 1; $try -le 3; $try++) {
        $fs = $null
        $resp = $null
        try {
            $req = [Net.HttpWebRequest]::Create($Base + "/dav/" + [uri]::EscapeDataString($remote))
            $req.Proxy = $null
            $req.Timeout = 30000
            $req.ReadWriteTimeout = 60000
            if ($have -gt 0) { $req.AddRange($have) }
            $resp = $req.GetResponse()
            $code = [int]$resp.StatusCode
            if ($code -eq 200) { $have = 0 }
            elseif ($code -eq 206) {
                # 续传防线（与 Java 侧 A03 同口径）：服务端必须回 Content-Range，
                # 且起点必须等于本地 .part 长度——否则返回的不是我们要的那一段，
                # 丢弃 .part 整份重下，绝不追加（否则会拼出「旧片 + 重复段」的损坏文件）。
                $cr = [string]$resp.Headers["Content-Range"]
                $start = -1
                if ($cr -match '^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$') { $start = [int64]$Matches[1] }
                if ($start -lt 0) {
                    if (Test-Path -LiteralPath $part) { Remove-Item -LiteralPath $part -Force }
                    $have = 0
                    throw ("Content-Range 不可解析，已丢弃分片准备整份重下：{0}" -f $cr)
                }
                if ($start -ne $have) {
                    $expect = $have
                    if (Test-Path -LiteralPath $part) { Remove-Item -LiteralPath $part -Force }
                    $have = 0
                    throw ("Content-Range 起点不符（期望 {0}，实际 {1}），已丢弃分片准备整份重下" -f $expect, $start)
                }
            }
            $mode = [IO.FileMode]::Create
            if ($have -gt 0) { $mode = [IO.FileMode]::Append }
            $fs = [IO.File]::Open($part, $mode)
            $buf = New-Object byte[] 65536
            $got = $have
            $lastPct = -1
            $label = $safe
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
            if (Move-Part $part $dest) { return "ok" }
            throw ("落盘失败：无法把 .part 转正为 " + $dest)
        } catch {
            $err = $_.Exception.Message
            if ($fs) { try { $fs.Close() } catch {} }
            if ($resp) { try { $resp.Close() } catch {} }
            if (Test-Path -LiteralPath $part) { $have = (Get-Item -LiteralPath $part).Length } else { $have = 0 }
            # v27 P4-1: 服务端回 416（请求范围超出文件）但 .part 已经够大 —— 视为已下完，直接转正
            if ($err -match '416' -and $have -gt 0 -and $want -gt 0 -and $have -ge $want) {
                if (Move-Part $part $dest) { return "ok" }
                $err = "落盘失败：无法把 .part 转正为 " + $dest
            }
            [Console]::WriteLine()
            Say ("  重试 {0}/3：{1}" -f $try, $err) "DarkYellow"
            Start-Sleep -Seconds 2
        }
    }
    return ("fail: " + $err)
}

# ================= 主流程 =================

$FindT0 = Get-Date
$IpGiven = ($Ip -ne "")
$From = "手动 -Ip"
if ($IpGiven) {
    $Base = "http://{0}:{1}" -f $Ip, $Port
} else {
    Say "正在查找电视果…" "Cyan"
    $dev = Resolve-Device
    if (-not $dev.Ip) {
        Say "找不到电视果：请确认电视果已开机、电脑和它连同一个路由器/Wi-Fi，或用 -Ip 192.168.x.x 手动指定。" "Red"
        exit 2
    }
    $Ip = $dev.Ip
    $From = $dev.From
    $Base = "http://{0}:{1}" -f $Ip, $Port
}
$FindSec = ((Get-Date) - $FindT0).TotalSeconds
Say ("电视果收藏批量下载  设备 {0}（{1}，{2:N1}s）  目录 {3}" -f $Base, $From, $FindSec, $Dir) "Cyan"
try { New-Item -ItemType Directory -Force -Path $Dir | Out-Null } catch {}

if ($IpGiven -and -not (Test-PortQuick $Ip $Port 400)) {
    Say ("连接设备失败：{0}:{1} 不可达" -f $Ip, $Port) "Red"
    Say ("已用 -Ip 指定 {0}：请确认它是电视果当前 IP；去掉 -Ip 可让脚本自动查找。" -f $Ip) "Red"
    exit 2
}

try {
    $raw = Get-WebText ($Base + "/api/favorites")
} catch {
    Say ("连接设备失败：{0}" -f $_.Exception.Message) "Red"
    if ($IpGiven) {
        Say ("已用 -Ip 指定 {0}：请确认它是电视果当前 IP；去掉 -Ip 可让脚本自动查找。" -f $Ip) "Red"
    } else {
        Say "请确认电视果已开机、面板可访问，然后重新运行。" "Red"
    }
    exit 2
}
Save-CacheIp $Ip

$recs = $raw | ConvertFrom-Json
if (-not $recs) { $recs = @() }
if ($recs.Count -eq 0) { Say "收藏为空，无需下载。" "Yellow"; exit 0 }

Say ("收藏共 {0} 条，开始比对…" -f $recs.Count) "Cyan"
Read-FavMap

$okNew = 0; $okSkip = 0; $fail = 0; $notOnDev = 0; $notVerified = 0
$sumNew = 0L; $t0 = Get-Date
$i = 0
foreach ($r in $recs) {
    $i++
    # 远端文件名（用于 /dav/ 请求）与本地文件名（用于落盘）分开处理：
    # 设备返回的 file / title 一律是不可信输入，本地落盘前必须净化，
    # 否则 "..\..\evil.bat" 会沿 .. 逃出下载目录、在用户权限下写出任意文件。
    $remoteName = [string]$r.file
    if ([string]::IsNullOrWhiteSpace($remoteName)) { $remoteName = ([string]$r.title) + ".mp4" }
    $name = Get-SafeFileName $remoteName
    if (-not $name) {
        $fail++
        Say ("[{0}/{1}] 失败：文件名非法，已跳过  {2}" -f $i, $recs.Count, $remoteName) "Red"
        continue
    }
    if (-not $r.downloaded) {
        $notOnDev++
        Say ("[{0}/{1}] 跳过：设备上尚未下载  {2}" -f $i, $recs.Count, $name) "DarkYellow"
        continue
    }
    # 设备端标记「完整性未验证」（partial）的文件一律不下——与 Web 收藏页
    # （favorites.html 把这类文件的播放/下载按钮置灰）同口径；
    # 旧 TV 的 /api/favorites 没有该字段时按未标记处理。
    if ($r.partial -eq $true) {
        $notVerified++
        Say ("[{0}/{1}] 跳过：完整性未验证（设备端标记），请先在面板重下  {2}" -f $i, $recs.Count, $name) "DarkYellow"
        continue
    }
    $want = [int64]$r.size
    if ($want -le 0) { $want = Get-RemoteSize $remoteName }
    if ($want -le 0) {
        $fail++
        Say ("[{0}/{1}] 失败：取不到远端大小  {2}" -f $i, $recs.Count, $name) "Red"
        continue
    }
    # build 168（v38 P1-06）：跨轮只凭持久化映射（收藏文件映射.txt）+ 长度判定跳过/续传；
    # 无映射者归属不明，一律分配新空位（不回用磁盘同名同长文件）。
    $baseName = $name
    $pick = Resolve-LocalName $remoteName $baseName $want
    $name = $pick.Name
    if ((-not $name) -or ($pick.Action -eq "fail")) {
        $fail++
        Say ("[{0}/{1}] 失败：同名冲突过多，已跳过  {2}" -f $i, $recs.Count, $baseName) "Red"
        continue
    }
    $dest = Join-Path $Dir $name
    if ($pick.Action -eq "skip") {
        $okSkip++
        Say ("[{0}/{1}] 跳过：已存在 {2} MB  {3}" -f $i, $recs.Count, (Mb $want), $name) "DarkGray"
        continue
    }
    Say ("[{0}/{1}] 下载 {2} MB  {3}" -f $i, $recs.Count, (Mb $want), $name) "Green"
    $res = Save-One $remoteName $want $i $recs.Count $name
    if ($res -eq "ok") {
        $okNew++; $sumNew += $want
        Set-FavMapEntry $remoteName $want $name
    }
    else { $fail++; Say ("  失败：{0}  {1}" -f $res, $name) "Red" }
}

$dt = (Get-Date) - $t0
Say ""
Say ("完成：新增 {0} 个（{1} MB）/ 跳过 {2} 个 / 失败 {3} 个 / 设备未下载 {4} 个 / 完整性未验证 {5} 个" -f $okNew, (Mb $sumNew), $okSkip, $fail, $notOnDev, $notVerified) "Cyan"
Say ("用时 {0:N0} 秒，目录：{1}" -f $dt.TotalSeconds, $Dir)
if ($fail -gt 0) { Say "有失败项：可直接重新运行本脚本，已下部分会自动续传。" "Yellow" }
if ($Open) { Start-Process explorer.exe $Dir }

if ($fail -gt 0) { exit 1 } else { exit 0 }
