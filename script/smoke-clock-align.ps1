# ============================================================================
# 阶段3-1 冒烟测试：时钟对齐基础设施
#
# 验的链路：
#   1 统一时钟源下限时（/live running=false）也下发 serverTimeMillis，且与本机时钟偏差 ≤5s；
#   2 开拍后 /live running=true 的 serverTimeMillis 同样为本机当前时刻（±5s），
#     并且单调不回退（两次采样第二次 >= 第一次）；
#   3 开拍写入的 actual_start_time（应用侧统一 Clock 换算）与 DB now(3) 偏差 ≤10s
#     —— 若应用按 UTC 而非 Asia/Shanghai 换算会整体偏 8 小时，此断言立刻失败；
#   4 出价响应 endTime 是 +08:00 墙钟（与 Redis endMillis 按东八区格式化一致）；
#   5 落锤写入的 actual_end_time 与 DB now(3) 偏差 ≤5s；
#   6 落锤后 /live running=false 仍带 serverTimeMillis（±5s）。
# WS 侧的 connected/pong 服务端时刻断言在 smoke-ws.ps1（WsProbe.java）里。
# ============================================================================

$ErrorActionPreference = 'Stop'
# 阶段5-4：Redis 容器名兼容两种形态——本地开发 my-redis / compose livebid-redis
$redisC = if ($env:LIVEBID_REDIS_CONTAINER) { $env:LIVEBID_REDIS_CONTAINER } elseif (& docker ps --filter 'name=^/livebid-redis$' --filter 'status=running' -q 2>$null) { 'livebid-redis' } else { 'my-redis' }
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$root = 'http://localhost:8080'

$pass = 0; $fail = 0
function Report([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) { $script:pass++; Write-Output "通过  $name  $detail" }
    else     { $script:fail++; Write-Output "失败  $name  $detail" }
}

Add-Type -AssemblyName System.Net.Http
$client = New-Object System.Net.Http.HttpClient

function Invoke-Case([string]$method, [string]$uri, $bodyObj, [string]$token) {
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::$method, $uri)
    if ($null -ne $bodyObj) {
        $json = $bodyObj | ConvertTo-Json -Depth 5
        $req.Content = New-Object System.Net.Http.StringContent($json, [System.Text.Encoding]::UTF8, 'application/json')
    }
    if ($token) { $req.Headers.Add('Authorization', "Bearer $token") }
    $resp = $client.SendAsync($req).GetAwaiter().GetResult()
    $bytes = $resp.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()
    $json2 = if ($bytes.Length -gt 0) { [System.Text.Encoding]::UTF8.GetString($bytes) | ConvertFrom-Json } else { $null }
    return [pscustomobject]@{ Status = [int]$resp.StatusCode; Json = $json2 }
}

$mysql = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe'
function Invoke-MySql([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    & $mysql @q 2>$null | Out-Null
    $ErrorActionPreference = $prevEap
}
function Invoke-MySqlScalar([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-N', '-B', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & $mysql @q 2>$null
    $ErrorActionPreference = $prevEap
    return (([string]($out | Select-Object -First 1))).Trim()
}
function Get-RedisHash([string]$key, [string]$field) {
    $out = & docker exec $redisC redis-cli HGET $key $field 2>$null
    return ([string]$out).Trim()
}
function Set-RedisHash([string]$key, [string]$field, [string]$value) {
    & docker exec $redisC redis-cli HSET $key $field $value 2>$null | Out-Null
}

function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'"
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}
function Live($goodsId) {
    return Invoke-Case GET "$root/goods/$goodsId/live" $null $null
}
function Wait-GoodsStatus([int]$goodsId, [string]$want, [int]$timeoutMs) {
    $deadline = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() + $timeoutMs
    while ([DateTimeOffset]::Now.ToUnixTimeMilliseconds() -lt $deadline) {
        $st = Invoke-MySqlScalar "select status from auction_goods where goods_id=$goodsId"
        if ($st -eq $want) { return $true }
        Start-Sleep -Milliseconds 250
    }
    return $false
}
# serverTimeMillis 是否落在本机参考时刻 mid 的 ±tol 内
function Test-Skew($live, [long]$mid, [long]$tol) {
    $v = $live.Json.data.serverTimeMillis
    if ($null -eq $v) { return $false }
    return ([Math]::Abs([long]$v - $mid) -le $tol)
}

$Anchor = New-Account 'smoke_clock_anchor' 1
$Aud    = New-Account 'smoke_clock_aud'    0
Write-Output "准备  商家=$($Anchor.UserId) 观众=$($Aud.UserId)"

# 建房 + 挂品（先不开播/不开拍，用来验 running=false 分支）
$roomCode = (Invoke-Case POST "$root/rooms" @{ roomTitle = '时钟对齐冒烟间' } $Anchor.Token).Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
$goodsId = (Invoke-Case POST "$root/goods" @{
        roomId = $roomId; goodsName = '时钟对齐拍品'; startPrice = 100.00; stepPrice = 10.00
    } $Anchor.Token).Json.data
if (-not $goodsId) { throw '挂拍品失败，无法继续' }
$key = "bid:goods:$goodsId"

# ============================================================================
# 1 未开拍：/live running=false 也带 serverTimeMillis（±5s）
# ============================================================================
Write-Output ''
Write-Output '---------- 1 /live running=false 分支下发服务端时刻 ----------'
$t1 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$live0 = Live $goodsId
$t2 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$mid0 = [long](($t1 + $t2) / 2)
Report '/live 未开拍 running=false' ($live0.Json.data.running -eq $false) "running=$($live0.Json.data.running)"
Report '/live running=false 带 serverTimeMillis（本机 ±5s）' (Test-Skew $live0 $mid0 5000) "serverTimeMillis=$($live0.Json.data.serverTimeMillis) 本机中点=$mid0"

# ============================================================================
# 2 开拍后：/live running=true 带 serverTimeMillis，且单调不回退
# ============================================================================
Write-Output ''
Write-Output '---------- 2 /live running=true 分支下发服务端时刻 ----------'
Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
$t1 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$s = Invoke-Case POST "$root/goods/$goodsId/start" $null $Anchor.Token
$t2 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
if ($s.Status -ne 200) { throw "开拍失败 HTTP=$($s.Status) code=$($s.Json.code) msg=$($s.Json.msg)" }
$live1 = Live $goodsId
$mid1 = [long](([DateTimeOffset]::Now.ToUnixTimeMilliseconds() + $t2) / 2)
Report '/live 开拍后 running=true' ($live1.Json.data.running -eq $true) "running=$($live1.Json.data.running) phase=$($live1.Json.data.phase)"
Report '/live running=true 带 serverTimeMillis（本机 ±5s）' (Test-Skew $live1 $mid1 5000) "serverTimeMillis=$($live1.Json.data.serverTimeMillis) 本机参考=$mid1"
Start-Sleep -Milliseconds 350
$live2 = Live $goodsId
Report '两次 /live 的 serverTimeMillis 单调不回退' ([long]$live2.Json.data.serverTimeMillis -ge [long]$live1.Json.data.serverTimeMillis) "first=$($live1.Json.data.serverTimeMillis) second=$($live2.Json.data.serverTimeMillis)"

# 应用侧按统一 Clock（Asia/Shanghai）写 actual_start_time：与 DB now(3) 偏差应在秒级
# （若误用 UTC 换算会偏 8 小时 = 28800s，此断言直接暴露）
$startSkew = Invoke-MySqlScalar "select abs(timestampdiff(SECOND, actual_start_time, now(3))) from auction_goods where goods_id=$goodsId"
Report 'currentGoods 写入的 actual_start_time 与 DB now(3) 偏差 ≤10s（时区收敛）' (([int]$startSkew) -le 10) "skew=${startSkew}s"

# ============================================================================
# 3 出价响应 endTime 为 +08:00 墙钟（与 Redis endMillis 一致）
# ============================================================================
Write-Output ''
Write-Output '---------- 3 出价响应 endTime 的时区口径 ----------'
$bidBody = @{
    bidPrice = 110; requestId = [guid]::NewGuid().ToString()
    clientTime = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
}
$bid = Invoke-Case POST "$root/goods/$goodsId/bid" $bidBody $Aud.Token
Report '出价成功 20000' ($bid.Status -eq 200 -and $bid.Json.code -eq 20000) "HTTP=$($bid.Status) code=$($bid.Json.code)"
$endMillis = [long](Get-RedisHash $key 'endMillis')
$expectEnd = [DateTimeOffset]::FromUnixTimeMilliseconds($endMillis).ToOffset([TimeSpan]::FromHours(8)).ToString('yyyy-MM-dd HH:mm:ss.fff')
Report '响应 endTime = Redis endMillis 按东八区墙钟格式化' ($bid.Json.data.endTime -eq $expectEnd) "endTime=$($bid.Json.data.endTime) 期望=$expectEnd"

# ============================================================================
# 4 落锤写入 actual_end_time 与 DB now(3) 偏差 ≤5s；落锤后 /live 仍带 serverTimeMillis
# ============================================================================
Write-Output ''
Write-Output '---------- 4 落锤时间时区口径与落锤后 /live ----------'
$now = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
Set-RedisHash $key 'endMillis' ($now + 800)
$settled = Wait-GoodsStatus $goodsId '3' 5000
Report '白盒到期：落锤成交 status=3' $settled "settled=$settled"
$endSkew = Invoke-MySqlScalar "select abs(timestampdiff(SECOND, actual_end_time, now(3))) from auction_goods where goods_id=$goodsId"
Report '落锤写入的 actual_end_time 与 DB now(3) 偏差 ≤5s（时区收敛）' (([int]$endSkew) -le 5) "skew=${endSkew}s"
$t1 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$live3 = Live $goodsId
$t2 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$mid3 = [long](($t1 + $t2) / 2)
Report '落锤后 /live running=false 仍带 serverTimeMillis（±5s）' (($live3.Json.data.running -eq $false) -and (Test-Skew $live3 $mid3 5000)) "running=$($live3.Json.data.running) serverTimeMillis=$($live3.Json.data.serverTimeMillis) 本机中点=$mid3"

# ---- 清理 -------------------------------------------------------------------
Invoke-MySql "delete from auction_order where goods_id=$goodsId"
Invoke-MySql "delete from bid_record where room_id=$roomId"
Invoke-MySql "delete from auction_goods where room_id=$roomId"
Invoke-MySql "delete from live_room where room_code='$roomCode'"
& docker exec $redisC redis-cli DEL "bid:goods:$goodsId" 2>$null | Out-Null
& docker exec $redisC redis-cli DEL "bid:rank:$goodsId" 2>$null | Out-Null

Write-Output ''
Write-Output "========== 时钟对齐冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
