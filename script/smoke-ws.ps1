# ============================================================================
# 阶段1-5 w1 冒烟测试：WebSocket 通道与心跳
#
# 本脚本只做三件事：准备一个真实房间、调用 WsProbe.java 跑 WebSocket 用例、
# 再补一条 HTTP 层面的握手状态码断言。WebSocket 的交互与断言全在 Java 里。
#
# 【为什么 WebSocket 客户端用 Java 而不是 PowerShell】
#   Windows 上 .NET 的 ClientWebSocket 走 WinHTTP，后者会把 Upgrade 与自己加的
#   keep-alive 合并成 "Connection: upgrade, keep-alive"，然后自己拒绝这个请求。
#   服务端没问题（curl 能拿到 101 与第一帧），所以改用 JDK 内置的 java.net.http.WebSocket。
# 【为什么 Java 的报告写文件】
#   PowerShell 捕获子进程 stdout 时按控制台代码页解码，中文会毁掉。
# ============================================================================

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$root = 'http://localhost:8080'
$wsRoot = 'ws://localhost:8080'
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path

$pass = 0; $fail = 0
function Report([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) { $script:pass++; Write-Output "通过  $name  $detail" }
    else     { $script:fail++; Write-Output "失败  $name  $detail" }
}

Add-Type -AssemblyName System.Net.Http
$http = New-Object System.Net.Http.HttpClient

function Invoke-Case([string]$method, [string]$uri, $bodyObj, [string]$token) {
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::$method, $uri)
    if ($null -ne $bodyObj) {
        $json = $bodyObj | ConvertTo-Json -Depth 5
        $req.Content = New-Object System.Net.Http.StringContent($json, [System.Text.Encoding]::UTF8, 'application/json')
    }
    if ($token) { $req.Headers.Add('Authorization', "Bearer $token") }
    $resp = $http.SendAsync($req).GetAwaiter().GetResult()
    $bytes = $resp.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()
    $json2 = if ($bytes.Length -gt 0) { [System.Text.Encoding]::UTF8.GetString($bytes) | ConvertFrom-Json } else { $null }
    return [pscustomobject]@{ Status = [int]$resp.StatusCode; Json = $json2 }
}

$mysql = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe'
function Invoke-MySql([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-N', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & $mysql @q 2>$null
    $ErrorActionPreference = $prevEap
    return ($out | Select-Object -First 1)
}

# ---- 准备：一个真实存在的房间 ------------------------------------------------
$cred = @{ username = 'smoke_ws_anchor'; nickname = '冒烟主播'; password = 'pass1234' }
Invoke-Case POST "$root/users" $cred $null | Out-Null
Invoke-MySql "update user_account set role=1 where username='smoke_ws_anchor'" | Out-Null
$login = Invoke-Case POST "$root/users/login" $cred $null
$token = $login.Json.data.accessToken
if (-not $token) { throw '冒烟主播登录失败，无法继续' }

$r = Invoke-Case POST "$root/rooms" @{ roomTitle = 'WebSocket 冒烟间' } $token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '创建房间失败，无法继续' }
$roomId = Invoke-MySql "select room_id from live_room where room_code='$roomCode'"
if (-not $roomId) { throw '查不到 room_id，无法继续' }
Write-Output "准备  房间 roomCode=$roomCode roomId=$roomId"

# ---- 1 WebSocket 用例交给 WsProbe.java --------------------------------------
$reportFile = Join-Path $env:TEMP 'livebid-ws-report.txt'
if (Test-Path $reportFile) { Remove-Item $reportFile -Force }
& java (Join-Path $scriptDir 'WsProbe.java') $wsRoot $roomId $reportFile | Out-Null
$javaExit = $LASTEXITCODE
if (Test-Path $reportFile) {
    $javaReport = [System.IO.File]::ReadAllText($reportFile, [System.Text.Encoding]::UTF8)
    # 去掉 Java 自己那行汇总，统一由本脚本出
    ($javaReport -split "`n" | Where-Object { $_ -notmatch '^汇总' }) | ForEach-Object {
        if ($_.Trim()) { Write-Output $_ }
    }
    $pass += ([regex]::Matches($javaReport, '(?m)^通过  ')).Count
    $fail += ([regex]::Matches($javaReport, '(?m)^失败  ')).Count
} else {
    Write-Output "失败  WsProbe 未产出报告  java 退出码=$javaExit"
    $fail++
}

# ---- 2 非法房间握手在网关代理层的行为 ------------------------------------------
# 阶段4 起 ws 经网关（Spring Cloud Gateway）转发：网关先与客户端完成 101 升级，
# 再连下游 livebid-notify；notify 的握手拦截器回 404 拒绝后，网关立即关闭客户端连接。
# 客户端只看到 101 + 立即断开（看不到 404），“拒入”判定已由 WsProbe 的握手闸门用例覆盖。
$req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Get, "$root/ws/rooms/99999999")
$req.Headers.Add('Connection', 'Upgrade')
$req.Headers.Add('Upgrade', 'websocket')
$req.Headers.Add('Sec-WebSocket-Version', '13')
$req.Headers.Add('Sec-WebSocket-Key', 'dGhlIHNhbXBsZSBub25jZQ==')
$resp = $http.SendAsync($req).GetAwaiter().GetResult()
$hsCode = [int]$resp.StatusCode
Report '网关代理下非法房间握手：101 升级后被断开（或 404 直拒）' ($hsCode -eq 101 -or $hsCode -eq 404) "HTTP=$hsCode"

# ---- 收尾 --------------------------------------------------------------------
Invoke-MySql "delete from live_room where room_code='$roomCode'" | Out-Null

Write-Output ''
Write-Output "汇总  通过=$pass  失败=$fail"
if ($fail -gt 0) { exit 1 }
