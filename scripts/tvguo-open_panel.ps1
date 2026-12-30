# tvguo-open_panel.ps1
# Pure ASCII only (PowerShell 5.1 reads no-BOM files as ANSI/GBK).
# Goal: locate the TV box running CastList and open http://IP:18090 in browser.
# No admin rights, no hosts edit, no Python. Just .NET UdpClient/TcpClient.
# Strategy (fast; same ideas as the phone app):
#   1) -Ip parameter
#   2) cached last-known IP (open_panel_last_ip.txt next to this script)
#   3) SSDP broadcast: stop 0.7s after the last reply, max 1.2s when silent
#   4) scan the local /24(s) for port 18090: 64 concurrent connects per wave, stop on first hit
#   Every candidate must answer /api/list with a JSON body containing "records".
# Log: <script dir>\open_panel.log

param(
    [string]$Ip = '',
    [switch]$EnableWebDav
)

$ErrorActionPreference = 'Stop'
$LOG = Join-Path $PSScriptRoot 'open_panel.log'
$CACHE = Join-Path $PSScriptRoot 'open_panel_last_ip.txt'

function Log([string]$m) {
    $line = (Get-Date).ToString('HH:mm:ss') + '  ' + $m
    [System.IO.File]::AppendAllText($LOG, $line + [Environment]::NewLine, [System.Text.UTF8Encoding]($false))
    Write-Host $line
}

# 300ms TCP probe: fail fast on dead LAN IPs instead of waiting for full HTTP/TCP timeouts
function Test-PortQuick([string]$targetHost, [int]$port, [int]$timeoutMs = 300) {
    try {
        $tc = New-Object System.Net.Sockets.TcpClient
        $iar = $tc.BeginConnect($targetHost, $port, $null, $null)
        $ok = $iar.AsyncWaitHandle.WaitOne($timeoutMs)
        if (-not $ok) { try { $tc.Close() } catch { }; return $false }
        try { $tc.EndConnect($iar) } catch { try { $tc.Close() } catch { }; return $false }
        try { $tc.Close() } catch { }
        return $true
    } catch { return $false }
}

# Fingerprint check: TCP reachable, then GET /api/list returns 200 and JSON contains "records"
function Test-Device([string]$targetHost, [int]$port, [int]$timeoutMs = 1500) {
    if (-not (Test-PortQuick $targetHost $port 300)) { return $false }
    try {
        $req = [Net.HttpWebRequest]::Create(('http://{0}:{1}/api/list' -f $targetHost, $port))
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
        } finally { try { $resp.Close() } catch { } }
    } catch { return $false }
}

# SSDP broadcast: collect replies, stop 0.7s after the last one (max 1.2s when nobody answers);
# validate candidates with Test-Device, return the first real box or ''
function Find-BySsdp([int]$port) {
    $udp = New-Object System.Net.Sockets.UdpClient
    try {
        $udp.Client.SetSocketOption([System.Net.Sockets.SocketOptionLevel]::Socket,
            [System.Net.Sockets.SocketOptionName]::ReuseAddress, $true)
        $any = New-Object System.Net.IPEndPoint -ArgumentList ([System.Net.IPAddress]::Any), 0
        $udp.Client.Bind($any)
        $udp.Client.ReceiveTimeout = 200
        $req = "M-SEARCH * HTTP/1.1`r`nHOST: 239.255.255.250:1900`r`nMAN: `"ssdp:discover`"`r`nMX: 1`r`nST: ssdp:all`r`n`r`n"
        $b = [System.Text.Encoding]::ASCII.GetBytes($req)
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
                $txt = [System.Text.Encoding]::UTF8.GetString($data)
                if ($txt -notmatch 'HTTP/1\.1 200') { continue }
                $cand = $null
                if ($txt -match '(?i)LOCATION:\s*http://([0-9]+\.[0-9]+\.[0-9]+\.[0-9]+)') { $cand = $Matches[1] }
                if (-not $cand) { $cand = $remote.Address.ToString() }
                if (-not $cand -or $cand -eq '0.0.0.0') { continue }
                if ($cands -notcontains $cand) { $cands.Add($cand) | Out-Null }
                $lastRx = Get-Date
            } catch { }
        }
        foreach ($c in $cands) {
            Log ('  SSDP candidate ' + $c)
            if (Test-Device $c $port) { return $c }
        }
    } catch { } finally { try { $udp.Close() } catch { } }
    return ''
}

# Local /24 prefixes: prefer physical NICs with a default gateway; virtual NICs go last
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
    return @($map.Keys | Sort-Object @{ Expression = { $map[$_] } }, @{ Expression = { $_ } })
}

# Scan one /24: 64 concurrent connects per wave (.NET WaitAny takes at most 64 handles),
# verify and return on the first hit; each wave waits up to 0.5s, whole prefix up to ~2.2s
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
            } catch { try { $c.Close() } catch { } }
        }
        $hit = ''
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
                    try { $it.C.Close() } catch { }
                    if (Test-Device $it.Ip $port) { $hit = $it.Ip; break }
                } catch { try { $it.C.Close() } catch { } }
            }
        } finally {
            foreach ($it in $items) { try { $it.C.Close() } catch { } }
        }
        if ($hit -ne '') { return $hit }
    }
    return ''
}

function Read-CacheIp {
    try {
        if (Test-Path $CACHE) {
            $t = [IO.File]::ReadAllText($CACHE).Trim()
            if ($t -match '^\d{1,3}(\.\d{1,3}){3}$') { return $t }
        }
    } catch { }
    return ''
}

function Save-CacheIp([string]$ip) {
    try {
        if ((Read-CacheIp) -ne $ip) { [IO.File]::WriteAllText($CACHE, $ip, (New-Object System.Text.UTF8Encoding($false))) }
    } catch { }
}

function Find-Box {
    $c = Read-CacheIp
    if ($c -ne '') {
        if (Test-Device $c 18090) { return @{ Ip = $c; From = 'cache' } }
        Log ('  cached IP ' + $c + ' unreachable, rediscovering ...')
    }
    Log '  SSDP broadcast ...'
    $ip = Find-BySsdp 18090
    if ($ip -ne '') { return @{ Ip = $ip; From = 'SSDP' } }
    foreach ($pre in @(Get-LocalPrefixes)) {
        Log ('  SSDP gave nothing, scanning ' + $pre + '1-254:18090 ...')
        $hit = Scan-Prefix $pre 18090
        if ($hit -ne '') { return @{ Ip = $hit; From = ('scan ' + $pre + '0/24') } }
    }
    return @{ Ip = ''; From = '' }
}

[System.IO.File]::WriteAllText($LOG, '', [System.Text.UTF8Encoding]($false))
$t0 = Get-Date
Log '=== open panel START ==='

$tvIp = ''
$from = ''

if ($Ip -ne '') {
    Log ('using -Ip parameter: ' + $Ip)
    $tvIp = $Ip
    $from = '-Ip parameter'
} else {
    $r = Find-Box
    if ($r.Ip -ne '') {
        $tvIp = $r.Ip
        $from = $r.From
        Save-CacheIp $tvIp
    }
}

if ($tvIp -eq '') {
    Log 'FAILED to locate TV box. Try: tvguo-open_panel.ps1 -Ip 192.168.x.x'
    Write-Host 'TV box not found. Try: powershell -File tvguo-open_panel.ps1 -Ip <BOX_IP>'
    # build 154 (S10): not-found must exit non-zero. The old code used a script-level
    # return (=> exit code 0), so the caller (the .bat launcher) could not tell
    # failure from success. tvguo-favpull.ps1 uses exit 2 for the same case.
    exit 2
}

$ms = [int]((Get-Date) - $t0).TotalMilliseconds
Log ('TV box IP = ' + $tvIp + ' (' + $from + ', ' + $ms + ' ms)')

if (-not (Test-PortQuick $tvIp 18090 500)) {
    Log 'WARN: port 18090 unreachable (service may be stopped)'
} else {
    Log 'port 18090 reachable'
}

# v22: optional WebDAV client setup (Windows Explorer -> \\IP@18090\DavWWWRoot)
# Only runs when -EnableWebDav is passed; requires administrator rights.
if ($EnableWebDav) {
    $admin = ([Security.Principal.WindowsPrincipal] [Security.Principal.WindowsIdentity]::GetCurrent()
        ).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    if (-not $admin) {
        Log 'WebDAV setup skipped: administrator rights required. Right-click BAT -> Run as administrator.'
        Write-Host 'WebDAV setup needs admin rights. Right-click the BAT and choose Run as administrator.'
    } else {
        Log 'WebDAV setup: starting WebClient service ...'
        try {
            Set-Service -Name WebClient -StartupType Manual -ErrorAction Stop
            Start-Service -Name WebClient -ErrorAction Stop
            Log 'WebDAV setup: WebClient started'
        } catch {
            Log ('WebDAV setup: WebClient start note: ' + $_.Exception.Message)
        }
        $k = 'HKLM:\SYSTEM\CurrentControlSet\Services\WebClient\Parameters'
        try {
            New-ItemProperty -Path $k -Name BasicAuthLevel -Value 2 -PropertyType DWord -Force -ErrorAction Stop | Out-Null
            Log 'WebDAV setup: BasicAuthLevel=2 (HTTP basic auth allowed)'
        } catch {
            Log ('WebDAV setup: registry failed: ' + $_.Exception.Message)
        }
        try {
            Restart-Service -Name WebClient -Force -ErrorAction Stop
            Log 'WebDAV setup: WebClient restarted'
        } catch {
            Log ('WebDAV setup: restart note: ' + $_.Exception.Message)
        }
        Log ('WebDAV path: \\' + $tvIp + '@18090\DavWWWRoot')
        Write-Host ('WebDAV ready. In Explorer address bar: \\' + $tvIp + '@18090\DavWWWRoot')
    }
}

$url = 'http://' + $tvIp + ':18090/'
Log ('opening ' + $url)
try {
    Start-Process $url
    Log 'browser launched'
} catch {
    Log ('launch failed: ' + $_.Exception.Message)
}
Log '=== open panel DONE ==='
