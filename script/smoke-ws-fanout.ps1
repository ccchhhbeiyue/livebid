# ============================================================================
# 阶段1-5 w2 冒烟测试：Redis Pub/Sub 扇出
#
# 验证的是「事件从 Redis 频道 → 订阅器 → 本机 WebSocket 连接」这条通路。
# 【为什么直接往 Redis 发消息而不是等出价】
#   w2 这一步还没有业务发布方（出价事件在 w3 才接上）。
#   而扇出链路上最容易被忽略的失败模式恰恰是订阅侧：
#   频道名对不上、模式订阅没生效、执行器把消息吞了 —— 这些与发布方是谁无关。
#   直接 PUBLISH 能把订阅侧单独验干净，w3 再验发布侧。
#
# 断言三件事：
#   本房间的事件被推到了连接上；
#   别的房间的事件不会被推过来（频道按房间隔离，不是广播全站）；
#   消息体原样转发（订阅器不反序列化，字节级一致）。
# ============================================================================

$ErrorActionPreference = 'Stop'
# 阶段5-4：Redis 容器名兼容两种形态——本地开发 my-redis / compose livebid-redis
$redisC = if ($env:LIVEBID_REDIS_CONTAINER) { $env:LIVEBID_REDIS_CONTAINER } elseif (& docker ps --filter 'name=^/livebid-redis$' --filter 'status=running' -q 2>$null) { 'livebid-redis' } else { 'my-redis' }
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

function Publish-RoomEvent([long]$roomId, [string]$json) {
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    # 走 stdin（-x）而不是命令行参数：Windows 的命令行解析会把 JSON 里的双引号
    # 当成参数分隔符吃掉，消息体到 Redis 时已经变成 {type:bid,roomId:87} 这种形状。
    # 实测踩过，现象是“连接收到了消息但断言匹配不上”，极易误判成服务端丢字段。
    $out = $json | & docker exec -i $redisC redis-cli -x PUBLISH "livebid:events:room:$roomId" 2>$null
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

$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '扇出冒烟间' } $token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '创建房间失败，无法继续' }
$roomId = [long](Invoke-MySql "select room_id from live_room where room_code='$roomCode'")
if (-not $roomId) { throw '查不到 room_id，无法继续' }
Write-Output "准备  房间 roomCode=$roomCode roomId=$roomId"

# ---- 1 后台起一个连接，等 9 秒收集消息 --------------------------------------
$reportFile = Join-Path $env:TEMP 'livebid-ws-fanout.txt'
if (Test-Path $reportFile) { Remove-Item $reportFile -Force }
$javaArgs = @((Join-Path $scriptDir 'WsProbe.java'), $wsRoot, "$roomId", $reportFile, 'event', '9000')
$proc = Start-Process -FilePath 'java' -ArgumentList $javaArgs -PassThru -WindowStyle Hidden
Start-Sleep -Milliseconds 2500   # 等连接建立 + 订阅就绪

# ---- 2 先发一条别的房间的事件：不该被这条连接收到 ---------------------------
$otherRoomId = $roomId + 100000
$otherJson = '{"type":"bid","roomId":' + $otherRoomId + ',"probe":"other-room"}'
$subscribers = Publish-RoomEvent $otherRoomId $otherJson
Report '别的房间有订阅者（应用确实订阅了频道）' ($subscribers -ge 1) "订阅者数量=$subscribers"

# ---- 3 再发本房间的事件：应该被推到连接上 -----------------------------------
$myJson = '{"type":"bid","roomId":' + $roomId + ',"goodsId":1,"probe":"my-room"}'
$subscribers2 = Publish-RoomEvent $roomId $myJson
Report '本房间有订阅者' ($subscribers2 -ge 1) "订阅者数量=$subscribers2"

# ---- 4 等探测程序收尾，读报告 -----------------------------------------------
$null = Wait-Process -Id $proc.Id -Timeout 25 -ErrorAction SilentlyContinue
if (-not $proc.HasExited) { Stop-Process -Id $proc.Id -Force }

if (-not (Test-Path $reportFile)) { throw '探测程序没有产出报告' }
$report = [System.IO.File]::ReadAllText($reportFile, [System.Text.Encoding]::UTF8)
($report -split "`n" | Where-Object { $_.Trim() -and $_ -notmatch '^汇总' }) | ForEach-Object { Write-Output "  $_" }

Report '连接建立时收到 connected' ($report.Contains('"type":"connected"')) '报告含 connected'
Report '本房间的事件被推到连接上' ($report.Contains('"probe":"my-room"')) '期望出现 probe=my-room'
Report '消息体原样转发（字段未被订阅器改写）' ($report.Contains('"goodsId":1')) '期望出现 goodsId=1'
Report '别的房间的事件没有被推过来' (-not $report.Contains('"probe":"other-room"')) '期望不出现 probe=other-room'

# ---- 收尾 --------------------------------------------------------------------
Invoke-MySql "delete from live_room where room_code='$roomCode'" | Out-Null

Write-Output ''
Write-Output "汇总  通过=$pass  失败=$fail"
if ($fail -gt 0) { exit 1 }
