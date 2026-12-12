# 代理探测：读系统代理 + 扫本机端口 + 识别 TUN 模式
# 用途：不靠记忆猜端口，每次自动找出可用代理
# 用法：. .\scripts\proxy-probe.ps1  然后调用 Get-WorkingProxy

function Get-SystemProxy {
    <#
      读 Windows 系统代理设置（HKCU Internet Settings）。
      这是 Master 说的「系统代理」模式 —— 开了代理软件后由它写这里。
    #>
    $reg = Get-ItemProperty -Path "HKCU:\Software\Microsoft\Windows\CurrentVersion\Internet Settings" -ErrorAction SilentlyContinue
    if (-not $reg -or $reg.ProxyEnable -ne 1 -or [string]::IsNullOrWhiteSpace($reg.ProxyServer)) {
        return $null
    }
    $raw = $reg.ProxyServer.Trim()
    # 形如 "http=127.0.0.1:7890;https=127.0.0.1:7890" 时取 https
    if ($raw -match '=') {
        $parts = @{}
        foreach ($seg in $raw.Split(';')) {
            $kv = $seg.Split('=', 2)
            if ($kv.Count -eq 2) { $parts[$kv[0].Trim().ToLower()] = $kv[1].Trim() }
        }
        $raw = if ($parts.ContainsKey('https')) { $parts['https'] }
               elseif ($parts.ContainsKey('http')) { $parts['http'] }
               else { $null }
        if (-not $raw) { return $null }
    }
    if ($raw -notmatch '^[\w.\-]+:\d+$') { return $null }
    return $raw
}

function Get-EnvProxy {
    foreach ($v in @("HTTPS_PROXY","https_proxy","ALL_PROXY","all_proxy","HTTP_PROXY","http_proxy")) {
        $val = [Environment]::GetEnvironmentVariable($v)
        if ($val -and $val -match '^(?:https?|socks5)://([\w.\-]+:\d+)/?$') {
            return $Matches[1]
        }
    }
    return $null
}

function Test-ProxyPort {
    param([string]$Endpoint, [int]$TimeoutMs = 1200)
    $hostName, $port = $Endpoint.Split(':')
    $c = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $c.BeginConnect($hostName, [int]$port, $null, $null)
        $ok = $iar.AsyncWaitHandle.WaitOne($TimeoutMs, $false)
        return ($ok -and $c.Connected)
    } catch { return $false } finally { $c.Close() }
}

function Test-ProxyWorks {
    <#
      真跑一次 HTTPS 请求判断代理是否真能用。
      只测端口通不够 —— 端口开着但代理进程挂了、或认证失败，都会表现为「通但没用」。
    #>
    param([string]$Endpoint, [int]$TimeoutSec = 15)
    try {
        $r = Invoke-WebRequest -Uri "https://api.github.com/rate_limit" `
            -Proxy "http://$Endpoint" -Headers @{ "User-Agent" = "proxy-probe" } `
            -TimeoutSec $TimeoutSec -ErrorAction Stop
        return ($r.StatusCode -eq 200)
    } catch { return $false }
}

function Find-ProxyPorts {
    <#
      扫本机常见代理端口。
      覆盖主流客户端默认值：Clash(7890/7891)、V2Ray(1080/10808)、
      Shadowsocks(1080)、SocksCap(1081)、Surge(6152)、
      以及一些国产工具常用的 15000-15100 段（Master 当前的 15088 就在这里）。
    #>
    $ports = @(
        7890, 7891, 7892, 7897, 7898,        # Clash / Clash Verge / Mihomo
        1080, 1081, 1086, 1087,              # V2Ray / SS / 通用 SOCKS
        10808, 10809,                         # v2rayN
        2080, 2081,                           # 通用
        6152, 6153,                           # Surge
        8888, 8889,                           # 通用 HTTP
        8080, 8081, 8118, 8123,               # 通用
        3128, 3130,                           # Squid
        15000, 15001, 15002, 15080, 15081,    # 国产工具常用段
        15088, 15089, 15090,
        10808, 20171, 20172,                  # 其他
        789, 7899
    ) | Sort-Object -Unique

    $live = @()
    foreach ($p in $ports) {
        if (Test-ProxyPort -Endpoint "127.0.0.1:$p") { $live += "127.0.0.1:$p" }
    }
    return $live
}

function Get-TunMode {
    <#
      识别 TUN / 虚拟网卡模式。
      这种模式下没有代理端口，流量在网卡层被接管 ——
      表现是「直连就能通外网，但找不到任何代理端口」。
    #>
    $virt = Get-NetAdapter -ErrorAction SilentlyContinue |
        Where-Object { $_.Status -eq 'Up' -and $_.InterfaceDescription -match 'TAP|TUN|WireGuard|Wintun|Clash|Mihomo|sing-box|v2ray|Netch' }
    return @($virt | Select-Object -ExpandProperty Name -ErrorAction SilentlyContinue)
}

function Get-WorkingProxy {
    <#
      主入口：按优先级找可用代理，找到即返回。
      顺序：系统代理 → 环境变量 → 端口扫描。
      每个候选都**真跑一次请求**验证，不只是端口通。
    #>
    param([switch]$Quiet)

    $candidates = [System.Collections.Generic.List[string]]::new()

    $sys = Get-SystemProxy
    if ($sys) { $candidates.Add($sys) }

    $env = Get-EnvProxy
    if ($env -and -not $candidates.Contains($env)) { $candidates.Add($env) }

    foreach ($p in (Find-ProxyPorts)) {
        if (-not $candidates.Contains($p)) { $candidates.Add($p) }
    }

    foreach ($c in $candidates) {
        if (Test-ProxyWorks -Endpoint $c) {
            if (-not $Quiet) { Write-Host "  ✅ 可用代理: $c" -ForegroundColor Green }
            return $c
        } elseif (-not $Quiet) {
            Write-Host "  ✗ $c 不可用" -ForegroundColor DarkGray
        }
    }

    # 全都没成 → 看是不是 TUN 模式
    $tun = Get-TunMode
    if ($tun.Count -gt 0) {
        if (-not $Quiet) {
            Write-Host "  未找到代理端口，但检测到虚拟网卡（TUN 模式）: $($tun -join ', ')" -ForegroundColor Yellow
            Write-Host "  → 直接连即可，流量已被网卡层接管" -ForegroundColor Yellow
        }
        return $null   # 无代理端点，直连就是走代理
    }

    if (-not $Quiet) { Write-Host "  未找到任何可用代理，将直连" -ForegroundColor Yellow }
    return $null
}

function Get-GitProxyArgs {
    <#
      给 git 用的参数数组。
      有代理 → -c http.proxy=http://xxx；无代理 → -c http.proxy=（清空，防旧配置干扰）。
      直接 splat：git @(Get-GitProxyArgs) push ...
    #>
    param([string]$Proxy)
    if ($Proxy) {
        return @("-c", "http.proxy=http://$Proxy", "-c", "https.proxy=http://$Proxy")
    }
    return @("-c", "http.proxy=", "-c", "https.proxy=")
}
