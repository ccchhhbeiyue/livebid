# ============================================================================
# 阶段2-1 冒烟测试：竞拍新规则（首手窗口 30s / 静默 5s / 确认 5s）
#
# 新规则（取代 1-3/b6 的防绝杀顺延）：
#   开拍后 30s 内无人出价 → 到期流拍；
#   每手有效出价把结束时刻重置为 now + 静默(5s) + 确认(5s) = 10s；
#   静默期满无人加价进入确认期（前 5s 后 5s 倒数），确认期加价回到重置循环；
#   确认期结束无人加价成交；商品不再自带 durationSeconds。
#
# 验的链路：
#   1 播种：热态带 quietMillis/confirmMillis=5000，endMillis=开拍+30s，
#     DB planned_end_time=开拍+30s，/live 首手窗口快照正确；
#   2 未到期不误锤：首手窗口未到时落锤扫描回 NOT_DUE，status 仍为 1；
#   3 首手出价：endMillis 重置为受理时刻+10s，响应 endTime 与 Redis 一致，
#     DB planned_end_time 不被改写（审计字段），/live 进入 quiet；
#   4 确认期：距结束 <5s 时 /live 报 closing；确认期内加价成功并重置回 quiet；
#     被拒的出价不改 endMillis / count；
#   5 过期不复活：热态 endMillis 已过时出价被拒 40906 且不改写 endMillis；
#     随后落锤流拍（无人出价）—— 此时 planned_end_time 尚未到（验证 selectBidding
#     不再依赖 planned_end_time，新规则下"真实到期早于审计字段"也能落锤）；
#   6 白盒到期成交：有人出价后把 endMillis 放到 0.8s 后，落锤成交（extend_count=0），
#     热态删除、/live running=false，迟到出价按已落锤拒 40906；
#   7 真实时序：出价后等 5.5s 进确认期（/live=closing），约 10s 后自然成交。
#
# 白盒手法说明：多个场景用 redis-cli 改热态 endMillis，把"即将到期/已过期"
# 精确造出来。等真实时间流逝既慢又不精确，被验的是 Lua 与调度器的判定逻辑。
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
function Get-RedisExists([string]$key) {
    $out = & docker exec $redisC redis-cli EXISTS $key 2>$null
    return [int](([string]$out).Trim())
}

function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'"
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}

function Bid($token, $goodsId, $price) {
    $body = @{ bidPrice = $price; requestId = [guid]::NewGuid().ToString(); clientTime = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() }
    return Invoke-Case POST "$root/goods/$goodsId/bid" $body $token
}
function Live($goodsId) {
    return Invoke-Case GET "$root/goods/$goodsId/live" $null $null
}

# 2-1 契约：不再有 durationSeconds，商品只带起拍价/步长
function New-Auction([string]$title, [double]$startYuan, [double]$stepYuan) {
    $r = Invoke-Case POST "$root/rooms" @{ roomTitle = $title } $Anchor.Token
    $roomCode = $r.Json.data
    if (-not $roomCode) { throw "建房失败：$title" }
    $roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
    $g = (Invoke-Case POST "$root/goods" @{
            roomId = $roomId; goodsName = $title; startPrice = $startYuan; stepPrice = $stepYuan
        } $Anchor.Token).Json.data
    if (-not $g) { throw "挂拍品失败：$title" }
    Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
    $t1 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
    $s = Invoke-Case POST "$root/goods/$g/start" $null $Anchor.Token
    $t2 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
    if ($s.Status -ne 200) { throw "开拍失败：$title HTTP=$($s.Status) code=$($s.Json.code) msg=$($s.Json.msg)" }
    $script:roomIds += $roomId
    $script:roomCodes += $roomCode
    $script:goodsIds += $g
    return [pscustomobject]@{ GoodsId = $g; Key = "bid:goods:$g"; RoomId = $roomId; RoomCode = $roomCode; Start1 = $t1; Start2 = $t2 }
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

# 期望参数，与 application.yml 的 auction.rule 保持一致。
$FIRST_BID_MS = [long]30000
$QUIET_MS = [long]5000
$CONFIRM_MS = [long]5000
$RESET_MS = $QUIET_MS + $CONFIRM_MS

$roomIds = @(); $roomCodes = @(); $goodsIds = @()

$Anchor = New-Account 'smoke_rule_anchor' 1
$Aud    = New-Account 'smoke_rule_aud'    0
Write-Output "准备  商家=$($Anchor.UserId) 观众=$($Aud.UserId) 首手窗口=${FIRST_BID_MS}ms 静默=${QUIET_MS}ms 确认=${CONFIRM_MS}ms"

# ============================================================================
# 1 播种：开拍规则时长与首手窗口
# ============================================================================
Write-Output ''
Write-Output '---------- 1 播种（首手窗口 30s + 规则时长） ----------'
$a = New-Auction '规则播种拍品' 100.00 10.00
$g = $a.GoodsId; $key = $a.Key
$end0 = [long](Get-RedisHash $key 'endMillis')
$quiet = [long](Get-RedisHash $key 'quietMillis')
$confirm = [long](Get-RedisHash $key 'confirmMillis')
Report '热态已播种 quietMillis=5000' ($quiet -eq $QUIET_MS) "quietMillis=$quiet"
Report '热态已播种 confirmMillis=5000' ($confirm -eq $CONFIRM_MS) "confirmMillis=$confirm"
Report '首手窗口 endMillis = 开拍时刻+30s' (($end0 -ge ($a.Start1 + $FIRST_BID_MS - 500)) -and ($end0 -le ($a.Start2 + $FIRST_BID_MS + 500))) "end0=$end0 允许区间=[$($a.Start1 + $FIRST_BID_MS - 500), $($a.Start2 + $FIRST_BID_MS + 500)]"
$windowSec = Invoke-MySqlScalar "select timestampdiff(SECOND, actual_start_time, planned_end_time) from auction_goods where goods_id=$g"
Report 'DB planned_end_time = 开拍+30s' ($windowSec -eq '30') "planned_end_time-actual_start_time=${windowSec}s"

$live = Live $g
Report '/live 首手窗口：running=true phase=waiting_first_bid' ($live.Json.data.running -eq $true -and $live.Json.data.phase -eq 'waiting_first_bid') "running=$($live.Json.data.running) phase=$($live.Json.data.phase)"
Report '/live 首手窗口：无人领先/零次出价/起拍价 100' (($null -eq $live.Json.data.topUserId) -and ($live.Json.data.bidCount -eq 0) -and ([double]$live.Json.data.currentPrice -eq 100.0)) "topUserId=$($live.Json.data.topUserId) bidCount=$($live.Json.data.bidCount) currentPrice=$($live.Json.data.currentPrice)"
Report '/live 首手窗口：endTimeMillis 与热态一致' ([long]$live.Json.data.endTimeMillis -eq $end0) "live=$($live.Json.data.endTimeMillis) redis=$end0"
Report '/live 返回规则时长 5000/5000' (([long]$live.Json.data.quietMillis -eq $QUIET_MS) -and ([long]$live.Json.data.confirmMillis -eq $CONFIRM_MS)) "quiet=$($live.Json.data.quietMillis) confirm=$($live.Json.data.confirmMillis)"

# ============================================================================
# 2 未到期不误锤：首手窗口未到时落锤扫描回 NOT_DUE
# ============================================================================
Write-Output ''
Write-Output '---------- 2 首手窗口未到，落锤扫描不误锤 ----------'
Start-Sleep -Milliseconds 1600
$st = Invoke-MySqlScalar "select status from auction_goods where goods_id=$g"
Report '超过 1 轮扫描后 status 仍为 1（未误锤）' ($st -eq '1') "status=$st"

# ============================================================================
# 3 首手出价：重置为 now+10s，DB planned_end_time 不动
# ============================================================================
Write-Output ''
Write-Output '---------- 3 首手出价（每手重置 now+10s） ----------'
$t1 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$r = Bid $Aud.Token $g 110
$t2 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$end1 = [long](Get-RedisHash $key 'endMillis')
Report '首手出价成功 20000' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
Report '出价后 endMillis = 受理时刻+10s（静默+确认）' (($end1 -ge ($t1 + $RESET_MS - 500)) -and ($end1 -le ($t2 + $RESET_MS + 500))) "end1=$end1 允许区间=[$($t1 + $RESET_MS - 500), $($t2 + $RESET_MS + 500)]"
$expectEnd1 = [DateTimeOffset]::FromUnixTimeMilliseconds($end1).ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss.fff')
Report '响应 endTime 与 Redis 新结束时刻一致' ($r.Json.data.endTime -eq $expectEnd1) "endTime=$($r.Json.data.endTime) 期望=$expectEnd1"
$remainPlanned = [int](Invoke-MySqlScalar "select timestampdiff(SECOND, now(3), planned_end_time) from auction_goods where goods_id=$g")
Report 'DB planned_end_time 不被出价改写（仍为首手窗口）' ($remainPlanned -ge 20) "距 planned_end_time 还有 ${remainPlanned}s"

$live = Live $g
Report '/live 出价后：phase=quiet' ($live.Json.data.phase -eq 'quiet') "phase=$($live.Json.data.phase)"
Report '/live 出价后：领先者/当前价/次数/结束时刻' (([long]$live.Json.data.topUserId -eq [long]$Aud.UserId) -and ([double]$live.Json.data.currentPrice -eq 110.0) -and ($live.Json.data.bidCount -eq 1) -and ([long]$live.Json.data.endTimeMillis -eq $end1)) "topUserId=$($live.Json.data.topUserId) price=$($live.Json.data.currentPrice) count=$($live.Json.data.bidCount) end=$($live.Json.data.endTimeMillis)"

# ============================================================================
# 4 确认期判定与加价回到循环
# ============================================================================
Write-Output ''
Write-Output '---------- 4 确认期（距结束 3s<确认窗口 5s）与加价重置 ----------'
$now = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
Set-RedisHash $key 'endMillis' ($now + 3000)
$live = Live $g
Report '/live 距结束 3s：phase=closing' ($live.Json.data.phase -eq 'closing') "phase=$($live.Json.data.phase)"
$t1 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$r = Bid $Aud.Token $g 120
$t2 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$end2 = [long](Get-RedisHash $key 'endMillis')
Report '确认期内加价成功（回到重置循环）' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
Report '确认期加价后 endMillis 重置为 now+10s' (($end2 -ge ($t1 + $RESET_MS - 500)) -and ($end2 -le ($t2 + $RESET_MS + 500))) "end2=$end2"
Start-Sleep -Milliseconds 300
$live = Live $g
Report '/live 重置后回到 phase=quiet' ($live.Json.data.phase -eq 'quiet') "phase=$($live.Json.data.phase)"
$countBefore = [long](Get-RedisHash $key 'count')
$r = Bid $Aud.Token $g 125          # 当前 120，需 >= 130
$end3 = [long](Get-RedisHash $key 'endMillis')
$countAfter = [long](Get-RedisHash $key 'count')
Report '加价不足被拒 40907' ($r.Status -eq 409 -and $r.Json.code -eq 40907) "code=$($r.Json.code)"
Report '被拒出价不改变 endMillis 与 count' (($end3 -eq $end2) -and ($countAfter -eq $countBefore)) "end=$end3 count=$countAfter"

# ============================================================================
# 5 过期不复活 + 无出价到期流拍（planned_end_time 未到也落锤）
# ============================================================================
Write-Output ''
Write-Output '---------- 5 过期拒绝 + 无出价到期流拍 ----------'
$b = New-Auction '规则流拍拍品' 50.00 5.00
$gb = $b.GoodsId; $keyb = $b.Key
$now = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
Set-RedisHash $keyb 'endMillis' ($now - 1000)
$expired = [long](Get-RedisHash $keyb 'endMillis')
$r = Bid $Aud.Token $gb 55
$afterExpired = [long](Get-RedisHash $keyb 'endMillis')
Report '已过结束时刻出价被拒 40906' ($r.Status -eq 409 -and $r.Json.code -eq 40906) "HTTP=$($r.Status) code=$($r.Json.code)"
Report '过期后迟到出价不改写 endMillis（不复活）' (($afterExpired -eq $expired) -or ($afterExpired -eq 0)) "before=$expired after=$afterExpired（0=调度器恰好先落锤删了热态，同样未复活）"

$settled = Wait-GoodsStatus $gb '4' 4000
$row = Invoke-MySqlScalar "select concat(status,'|',bid_count,'|',ifnull(top_user_id,'null'),'|',extend_count) from auction_goods where goods_id=$gb"
$plannedAhead = Invoke-MySqlScalar "select planned_end_time > NOW(3) from auction_goods where goods_id=$gb"
Report '无出价到期：落锤流拍 status=4' $settled "row=$row"
Report '流拍快照：bid_count=0 top_user_id=null extend_count=0' ($row -eq '4|0|null|0') "row=$row"
Report '落锤发生在 planned_end_time 之前（selectBidding 不依赖它）' ($plannedAhead -eq '1') "planned_end_time>AUTO_NOW(3)=$plannedAhead"
Report '流拍后热态已删除' ((Get-RedisExists $keyb) -eq 0) "EXISTS=$(Get-RedisExists $keyb)"
$live = Live $gb
Report '/live 流拍后 running=false' ($live.Json.data.running -eq $false -and $null -eq $live.Json.data.phase) "running=$($live.Json.data.running) phase=$($live.Json.data.phase)"

# ============================================================================
# 6 白盒到期成交（planned_end_time 未到也落锤）
# ============================================================================
Write-Output ''
Write-Output '---------- 6 有人出价白盒到期成交 ----------'
$c = New-Auction '规则成交拍品' 50.00 5.00
$gc = $c.GoodsId; $keyc = $c.Key
$r = Bid $Aud.Token $gc 55
Report '成交拍品出价成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "code=$($r.Json.code)"
$now = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
Set-RedisHash $keyc 'endMillis' ($now + 800)
$settled = Wait-GoodsStatus $gc '3' 4000
$row = Invoke-MySqlScalar "select concat(status,'|',current_price,'|',ifnull(top_user_id,'null'),'|',bid_count,'|',extend_count) from auction_goods where goods_id=$gc"
$plannedAhead = Invoke-MySqlScalar "select planned_end_time > NOW(3) from auction_goods where goods_id=$gc"
Report '出价后到期：落锤成交 status=3' $settled "row=$row"
Report "成交快照：current_price=55.00 top_user_id=$($Aud.UserId) bid_count=1 extend_count=0" ($row -eq "3|55.00|$($Aud.UserId)|1|0") "row=$row"
Report '成交落锤发生在 planned_end_time 之前' ($plannedAhead -eq '1') "planned_end_time>NOW(3)=$plannedAhead"
Report '成交后热态已删除' ((Get-RedisExists $keyc) -eq 0) "EXISTS=$(Get-RedisExists $keyc)"
$live = Live $gc
Report '/live 成交后 running=false' ($live.Json.data.running -eq $false) "running=$($live.Json.data.running)"
$r = Bid $Aud.Token $gc 60
Report '已成交拍品迟到出价拒 40906（按 DB 状态翻译）' ($r.Status -eq 409 -and $r.Json.code -eq 40906) "HTTP=$($r.Status) code=$($r.Json.code)"

# ============================================================================
# 7 真实时序：5s 静默 → 确认期 → 约 10s 后自然成交
# ============================================================================
Write-Output ''
Write-Output '---------- 7 真实时序：静默 5s → 确认期 → 约 10s 成交 ----------'
$d = New-Auction '规则自然成交拍品' 50.00 5.00
$gd = $d.GoodsId; $keyd = $d.Key
$t1 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$r = Bid $Aud.Token $gd 55
Report '自然成交拍品出价成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "code=$($r.Json.code)"
$live = Live $gd
Report '出价后立即可见 phase=quiet' ($live.Json.data.phase -eq 'quiet') "phase=$($live.Json.data.phase)"
Start-Sleep -Milliseconds 5500
$live = Live $gd
Report '静默 5.5s 后 /live phase=closing（进入确认期）' ($live.Json.data.phase -eq 'closing') "phase=$($live.Json.data.phase)"
$settled = Wait-GoodsStatus $gd '3' 7000
$t2 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$elapsed = $t2 - $t1
$price = Invoke-MySqlScalar "select current_price from auction_goods where goods_id=$gd"
Report '约 10s 后自然落锤成交 status=3' ($settled -and $price -eq '55.00') "price=$price elapsed=${elapsed}ms"
Report '成交耗时在 9.5s~13s 区间（出价后 10s + 扫描延迟）' (($elapsed -ge 9500) -and ($elapsed -le 13000)) "elapsed=${elapsed}ms"
Report '自然成交后热态已删除' ((Get-RedisExists $keyd) -eq 0) "EXISTS=$(Get-RedisExists $keyd)"

# ---- 清理 -------------------------------------------------------------------
Invoke-MySql "delete from auction_order where goods_id in ($($goodsIds -join ','))"
Invoke-MySql "delete from bid_record where room_id in ($($roomIds -join ','))"
Invoke-MySql "delete from auction_goods where room_id in ($($roomIds -join ','))"
Invoke-MySql "delete from live_room where room_code in ($((($roomCodes | ForEach-Object { "'$_'" }) -join ',')))"
foreach ($id in $goodsIds) {
    & docker exec $redisC redis-cli DEL "bid:goods:$id" 2>$null | Out-Null
    & docker exec $redisC redis-cli DEL "bid:rank:$id" 2>$null | Out-Null
}

Write-Output ''
Write-Output "========== 竞拍新规则冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0

