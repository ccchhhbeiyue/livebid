# ============================================================================
# 阶段1-6 d3 冒烟：第二段落锤（成交/流拍）+ 兜底 + 房间清理 + 事件
#
# 验的是「冻结之后」这一段：
#   1. 成交：有人出价 → status=3、房间当前拍品被清、推一条带最终榜单的 settle 事件；
#   2. 流拍：无人出价 → status=4、事件里 bidderId=0 且没有榜单；
#   3. 兜底：热态键被删（模拟 Redis 丢 key）→ 必须按 bid_record 重建并成交，
#      绝不能因为「读不到热态」就判流拍 —— 那是资损方向的错误；
#   4. 房间守卫：第二段延迟执行时，主播已开了下一件拍品 → 不得把新拍品清掉；
#   5. 幂等：重复扫描不改动终态，error.log 全程无增长；
#   6. 建单（1-7/b）：成交 → 同一事务内创建订单（快照完整、支付截止=落锤时刻+30m），
#      流拍不建单；第二段重跑撞 uk_goods → 幂等返回存量订单号，不产生第二单。
#
# 【为什么场景 1/2 要用白盒改热态 endMillis】
# 新规则（2-1）：开拍 30s 内无人出价流拍；出价后每手重置为 now + 5s 静默 + 5s 确认。
# 本脚本验的是「冻结之后」这一段，等真实 10s 周期既慢又没必要 ——
# 场景 1 出价成功后用 redis-cli 把 endMillis 收到 0.8s 后，下一轮 1s 扫描即落锤；
# 场景 2 直接把首手窗口 endMillis 改到过去，模拟 30s 无人出价到期流拍。
# 规则本身的真实时序由 smoke-bid-rule.ps1 覆盖。
# ============================================================================

$ErrorActionPreference = 'Stop'
# 阶段5-4：Redis 容器名兼容两种形态——本地开发 my-redis / compose livebid-redis
$redisC = if ($env:LIVEBID_REDIS_CONTAINER) { $env:LIVEBID_REDIS_CONTAINER } elseif (& docker ps --filter 'name=^/livebid-redis$' --filter 'status=running' -q 2>$null) { 'livebid-redis' } else { 'my-redis' }
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$repoRoot = Split-Path -Parent $PSScriptRoot
$scriptDir = $PSScriptRoot
$root = 'http://localhost:8080'
$wsRoot = 'ws://localhost:8080'
if (-not $env:DB_USERNAME) { $env:DB_USERNAME = [Environment]::GetEnvironmentVariable('DB_USERNAME', 'User') }
if (-not $env:DB_PASSWORD) { $env:DB_PASSWORD = [Environment]::GetEnvironmentVariable('DB_PASSWORD', 'User') }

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
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    & $mysql @q 2>$null | Out-Null
    $ErrorActionPreference = $prevEap
}

# 取一行结果并按制表符切成数组。-N 让 mysql 不打表头、NULL 原样打成 "NULL"。
# 前面的逗号不能省：PowerShell 函数返回会把数组摊平，单列结果会退化成字符串。
function Get-DbRow([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-N', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & $mysql @q 2>$null
    $ErrorActionPreference = $prevEap
    $line = @($out) | Select-Object -First 1
    if ([string]::IsNullOrWhiteSpace([string]$line)) { return $null }
    return ,(@($line -split "`t" | ForEach-Object { $_.Trim() }))
}

function Invoke-Redis([string[]]$redisArgs) {
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & docker exec $redisC redis-cli @redisArgs 2>$null
    $ErrorActionPreference = $prevEap
    # 前面那个逗号不能省：单行输出时调用方拿到的是字符串本身，$r[0] 会取到第一个字符。
    return ,@($out)
}
function Get-RedisValue([string[]]$redisArgs) {
    $r = Invoke-Redis $redisArgs
    if ($r.Count -eq 0) { return '' }
    return ([string]$r[0]).Trim()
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

$goodsIds = @()
# 场景1 建出的订单号，供场景4 重跑后比对「订单号不变」。
$orderIdG1 = ''
function New-Goods([string]$title, [double]$startYuan, [double]$stepYuan) {
    $g = (Invoke-Case POST "$root/goods" @{
            roomId = $script:roomId; goodsName = $title; startPrice = $startYuan
            stepPrice = $stepYuan
        } $Anchor.Token).Json.data
    if (-not $g) { throw "挂拍品失败：$title" }
    $s = Invoke-Case POST "$root/goods/$g/start" $null $Anchor.Token
    if ($s.Status -ne 200) { throw "开拍失败：$title HTTP=$($s.Status) code=$($s.Json.code) msg=$($s.Json.msg)" }
    $script:goodsIds += $g
    return [pscustomobject]@{ GoodsId = $g; Key = "bid:goods:$g"; RankKey = "bid:rank:$g" }
}

function Get-GoodsRow([long]$goodsId) {
    return Get-DbRow ("select status, current_price, top_user_id, bid_count, extend_count, " +
        "actual_end_time, top_bid_time from auction_goods where goods_id = $goodsId")
}

# 后台起一个 WebSocket 探测进程，收集 waitMs 毫秒内收到的全部消息。
function Start-Probe([long]$roomId, [int]$waitMs, [string]$tag) {
    $reportFile = Join-Path $env:TEMP "livebid-settle-$tag.txt"
    if (Test-Path $reportFile) { Remove-Item $reportFile -Force }
    $javaArgs = @((Join-Path $scriptDir 'WsProbe.java'), $wsRoot, "$roomId", $reportFile, 'event', "$waitMs")
    return [pscustomobject]@{
        Proc = (Start-Process -FilePath 'java' -ArgumentList $javaArgs -PassThru -WindowStyle Hidden)
        Report = $reportFile
    }
}

function Read-Probe($probe) {
    $null = Wait-Process -Id $probe.Proc.Id -Timeout 40 -ErrorAction SilentlyContinue
    if (-not $probe.Proc.HasExited) { Stop-Process -Id $probe.Proc.Id -Force }
    if (-not (Test-Path $probe.Report)) { throw "探测程序没有产出报告：$($probe.Report)" }
    $text = [System.IO.File]::ReadAllText($probe.Report, [System.Text.Encoding]::UTF8)
    $events = @()
    foreach ($line in ($text -split "`n")) {
        if ($line -match '^收到\s+(\{.*\})\s*$') { $events += ($Matches[1] | ConvertFrom-Json) }
    }
    return $events
}

# ---- 准备：主播 + 两个观众，一个房间开播 --------------------------------------
$Anchor = New-Account 'smoke_fin_anchor' 1
$AudA   = New-Account 'smoke_fin_auda'   0
$AudB   = New-Account 'smoke_fin_audb'   0
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '落锤收尾冒烟间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = [long]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId)
$rs = Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token
if ($rs.Status -ne 200) { throw "开播失败 HTTP=$($rs.Status)" }

$errLog = Join-Path $repoRoot 'logs\livebid-error.log'
$errBefore = if (Test-Path $errLog) { (Get-Item $errLog).Length } else { 0 }
Write-Output "准备  roomId=$roomId 主播=$($Anchor.UserId) 观众A=$($AudA.UserId) 观众B=$($AudB.UserId) error.log 基线=$errBefore 字节"

try {
    # ========================================================================
    # 场景 1：有人出价 → 成交
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景1 有人出价 → 成交 ----------'
    # 先连上再开拍：否则 2 秒的拍品可能在探测进程连上之前就落锤了。
    $probe1 = Start-Probe $roomId 12000 'sold'
    Start-Sleep -Milliseconds 2500

    $a = New-Goods '落锤成交拍品' 100.00 10.00
    $g1 = $a.GoodsId
    $r = Bid $AudA.Token $g1 110
    Report '出价 110 成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
    $aSoon = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() + 800
    Invoke-Redis @('HSET', $a.Key, 'endMillis', "$aSoon") | Out-Null

    Start-Sleep -Seconds 5     # 0.8 秒到期 + 1 秒扫描 + 第二段
    $row = Get-GoodsRow $g1
    Report '终态 status=3（已成交）' ($row[0] -eq '3') "status=$($row[0])"
    Report '成交价 110.00' ($row[1] -eq '110.00') "current_price=$($row[1])"
    Report '买受人=观众A' ([string]$row[2] -eq [string]$AudA.UserId) "top_user_id=$($row[2]) 期望=$($AudA.UserId)"
    Report '出价次数=1' ($row[3] -eq '1') "bid_count=$($row[3])"

    # ---- 1-7/b 订单侧断言：成交必须在同一事务内建单 --------------------------
    $oc = (Get-DbRow "select count(*) from auction_order where goods_id = $g1")[0]
    Report '成交后已创建订单（且仅 1 条）' ($oc -eq '1') "订单数=$oc"
    if ($oc -eq '1') {
        $o = Get-DbRow ("select order_id, status, buyer_id, seller_id, deal_price, goods_name, " +
            "ifnull(final_bid_id, 'NULL'), timestampdiff(second, settle_time, pay_expire_time), room_id " +
            "from auction_order where goods_id = $g1")
        $orderIdG1 = [string]$o[0]
        $bidRec = (Get-DbRow "select record_id from bid_record where goods_id = $g1 and status = 1")[0]
        Report '订单存在雪花订单号（非空非零）' ($o[0] -ne 'NULL' -and [long]$o[0] -gt 0) "order_id=$($o[0])"
        Report '订单初始状态=0（待支付）' ($o[1] -eq '0') "status=$($o[1])"
        Report '订单买受人=落锤最高出价人 A' ([string]$o[2] -eq [string]$AudA.UserId) "buyer_id=$($o[2]) 期望=$($AudA.UserId)"
        Report '订单卖家=拍品归属主播（快照）' ([string]$o[3] -eq [string]$Anchor.UserId) "seller_id=$($o[3]) 期望=$($Anchor.UserId)"
        Report '订单成交价快照=110.00' ($o[4] -eq '110.00') "deal_price=$($o[4])"
        Report '订单商品名快照=落锤成交拍品' ($o[5] -eq '落锤成交拍品') "goods_name=$($o[5])"
        Report 'final_bid_id 指向唯一有效出价流水' ([string]$o[6] -eq [string]$bidRec) "final_bid_id=$($o[6]) 流水=$bidRec"
        Report '支付截止=落锤后 30 分钟（1800 秒）' ($o[7] -eq '1800') "差值秒=$($o[7])"
        Report '订单 room_id 正确' ([string]$o[8] -eq [string]$roomId) "room_id=$($o[8])"
    }

    $cur = (Get-DbRow "select ifnull(current_goods_id, 'NULL') from live_room where room_id = $roomId")[0]
    Report '房间当前拍品已清空' ($cur -eq 'NULL') "current_goods_id=$cur"

    # 落锤后热态已删，Lua 只能回「不在竞拍中」；service 按 DB status 改报 40906 已结束。
    $r = Bid $AudA.Token $g1 120
    Report '落锤后出价被拒 40906（已结束）' ($r.Status -eq 409 -and $r.Json.code -eq 40906) "HTTP=$($r.Status) code=$($r.Json.code)"

    $rank = (Invoke-Case GET "$root/goods/$g1/rank?top=10" $null $null).Json.data
    Report '落锤后最终榜单仍可查' (@($rank).Count -eq 1 -and $rank[0].userId -eq $AudA.UserId) "条数=$(@($rank).Count) 首名=$($rank[0].userId)"

    $events = Read-Probe $probe1
    $settles = @($events | Where-Object { $_.type -eq 'settle' })
    Report '收到且只收到一条 settle 事件' ($settles.Count -eq 1) "settle 条数=$($settles.Count) 全部类型=$(($events | ForEach-Object { $_.type }) -join ',')"
    if ($settles.Count -eq 1) {
        $e = $settles[0]
        Report '事件 goodsId 正确' ($e.goodsId -eq $g1) "goodsId=$($e.goodsId)"
        Report '事件 roomId 正确' ($e.roomId -eq $roomId) "roomId=$($e.roomId)"
        Report '事件 bidderId=买受人' ($e.bidderId -eq $AudA.UserId) "bidderId=$($e.bidderId)"
        Report '事件 currentPrice=110.00' ([double]$e.currentPrice -eq 110) "currentPrice=$($e.currentPrice)"
        Report '事件 bidCount=1' ($e.bidCount -eq 1) "bidCount=$($e.bidCount)"
        Report '事件 endTimeMillis 非 0（落锤时刻）' ($e.endTimeMillis -gt 0) "endTimeMillis=$($e.endTimeMillis)"
        Report '事件带最终榜单 from=1 to=1' ($e.rankDiff.from -eq 1 -and $e.rankDiff.to -eq 1) "from=$($e.rankDiff.from) to=$($e.rankDiff.to)"
        Report '榜单首名是买受人' ($e.rankDiff.entries[0].userId -eq $AudA.UserId) "entries[0].userId=$($e.rankDiff.entries[0].userId)"
    }

    # ========================================================================
    # 场景 2：无人出价 → 流拍
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景2 无人出价 → 流拍 ----------'
    $probe2 = Start-Probe $roomId 10000 'unsold'
    Start-Sleep -Milliseconds 2500

    $b = New-Goods '落锤流拍拍品' 100.00 10.00
    $g2 = $b.GoodsId
    # 无人出价：把首手窗口的 endMillis 直接改到过去，模拟 30s 窗口到期流拍。
    Invoke-Redis @('HSET', $b.Key, 'endMillis', '1') | Out-Null

    Start-Sleep -Seconds 5
    $row = Get-GoodsRow $g2
    Report '终态 status=4（已流拍）' ($row[0] -eq '4') "status=$($row[0])"
    Report '流拍时成交价=起拍价 100.00' ($row[1] -eq '100.00') "current_price=$($row[1])"
    Report '流拍时 top_user_id 为 NULL' ($row[2] -eq 'NULL') "top_user_id=$($row[2])"
    Report '流拍时 bid_count=0' ($row[3] -eq '0') "bid_count=$($row[3])"
    $cur = (Get-DbRow "select ifnull(current_goods_id, 'NULL') from live_room where room_id = $roomId")[0]
    Report '流拍后房间当前拍品已清空' ($cur -eq 'NULL') "current_goods_id=$cur"
    $oc2 = (Get-DbRow "select count(*) from auction_order where goods_id = $g2")[0]
    Report '流拍不建单（订单数 0）' ($oc2 -eq '0') "订单数=$oc2"

    $events = Read-Probe $probe2
    $settles = @($events | Where-Object { $_.type -eq 'settle' })
    Report '流拍也推一条 settle 事件' ($settles.Count -eq 1) "settle 条数=$($settles.Count)"
    if ($settles.Count -eq 1) {
        $e = $settles[0]
        Report '流拍事件 bidderId=0（无买受人）' ($e.bidderId -eq 0) "bidderId=$($e.bidderId)"
        Report '流拍事件 currentPrice=起拍价' ([double]$e.currentPrice -eq 100) "currentPrice=$($e.currentPrice)"
        Report '流拍事件没有榜单（rankDiff 为 null）' ($null -eq $e.rankDiff) "rankDiff=$($e.rankDiff)"
    }

    # ========================================================================
    # 场景 3：热态丢失 → 按 bid_record 兜底重建并成交
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景3 热态丢失 → bid_record 兜底 ----------'
    $c = New-Goods '落锤兜底拍品' 100.00 10.00
    $g3 = $c.GoodsId
    $r = Bid $AudA.Token $g3 110
    Report 'A 出价 110 成功' ($r.Status -eq 200) "HTTP=$($r.Status)"
    $r = Bid $AudB.Token $g3 120
    Report 'B 出价 120 成功' ($r.Status -eq 200) "HTTP=$($r.Status)"

    # 白盒：模拟 Redis 丢 key（重启 / 键被逐出 / 开拍时播种失败）。
    # 此时 DB 仍是竞拍中，Lua 只能回 NOT_FOUND —— 正是兜底分支要处理的情形。
    Invoke-Redis @('DEL', $c.Key) | Out-Null
    $ex = Get-RedisValue @('EXISTS', $c.Key)
    Report '热态键已被删除（模拟丢失）' ($ex -eq '0') "EXISTS=$ex"

    Start-Sleep -Seconds 5
    $row = Get-GoodsRow $g3
    Report '兜底后仍判成交 status=3（没有误判流拍）' ($row[0] -eq '3') "status=$($row[0])"
    Report '兜底成交价=流水最高价 120.00' ($row[1] -eq '120.00') "current_price=$($row[1])"
    Report '兜底买受人=出价最高的观众B' ([string]$row[2] -eq [string]$AudB.UserId) "top_user_id=$($row[2]) 期望=$($AudB.UserId)"
    Report '兜底出价次数=有效流水条数 2' ($row[3] -eq '2') "bid_count=$($row[3])"
    Report '兜底 extend_count 记 0（2-1 取消顺延后恒 0）' ($row[4] -eq '0') "extend_count=$($row[4])"
    Report '兜底 top_bid_time 取自最高价那条流水' ($row[6] -ne 'NULL') "top_bid_time=$($row[6])"

    $tail = Get-Content -Path (Join-Path $repoRoot 'logs\livebid.log') -Tail 8000 -Encoding UTF8
    $warn = @($tail | Select-String -Pattern '热态丢失')
    Report '日志留下「热态丢失」WARN 痕迹' ($warn.Count -ge 1) "命中=$($warn.Count)"

    # 兜底成交同样要建单（建单在第二段，与快照来路无关），且买受人/价格取自重建快照。
    $oc3 = (Get-DbRow "select count(*) from auction_order where goods_id = $g3")[0]
    Report '兜底成交也建单（订单数 1）' ($oc3 -eq '1') "订单数=$oc3"
    if ($oc3 -eq '1') {
        $o3 = Get-DbRow "select buyer_id, deal_price, ifnull(final_bid_id, 'NULL') from auction_order where goods_id = $g3"
        $recB = (Get-DbRow "select record_id from bid_record where goods_id = $g3 and status = 1 order by bid_price desc limit 1")[0]
        Report '兜底订单买受人=观众B' ([string]$o3[0] -eq [string]$AudB.UserId) "buyer_id=$($o3[0]) 期望=$($AudB.UserId)"
        Report '兜底订单成交价=120.00' ($o3[1] -eq '120.00') "deal_price=$($o3[1])"
        Report '兜底订单 final_bid_id=最高价流水' ([string]$o3[2] -eq [string]$recB) "final_bid_id=$($o3[2]) 流水=$recB"
    }

    # ========================================================================
    # 场景 4：第二段延迟执行时不得清掉主播新开的拍品
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景4 房间清理守卫 ----------'
    # 先开下一件拍品 B（房间当前拍品指向 B），再把已成交的 A 白盒退回 status=2，
    # 让扫描器把 A 的第二段「延迟重跑」一遍 —— 此刻 clearCurrentGoods 的守卫必须拦住。
    $d = New-Goods '落锤守卫拍品' 100.00 10.00
    $g4 = $d.GoodsId
    Invoke-MySql "update auction_goods set status = 2 where goods_id = $g1"
    $st = (Get-GoodsRow $g1)[0]
    Report 'A 已被白盒退回结算中' ($st -eq '2') "status=$st"

    Start-Sleep -Seconds 3
    $rowA = Get-GoodsRow $g1
    Report 'A 的第二段重跑成功（回到 status=3）' ($rowA[0] -eq '3') "status=$($rowA[0])"
    $rowB = Get-GoodsRow $g4
    Report '新拍品 B 仍是竞拍中' ($rowB[0] -eq '1') "status=$($rowB[0])"
    $exB = Get-RedisValue @('EXISTS', $d.Key)
    Report 'B 的热态键仍在（没被误清）' ($exB -eq '1') "EXISTS=$exB"
    $cur = (Get-DbRow "select ifnull(current_goods_id, 'NULL') from live_room where room_id = $roomId")[0]
    Report '房间当前拍品仍指向 B（没被落锤误清）' ([string]$cur -eq [string]$g4) "current_goods_id=$cur 期望=$g4"

    # 第二段重跑会对同一拍品再次发起建单 —— 必须撞 uk_goods 后幂等返回，不能产生第二单。
    $oc4 = (Get-DbRow "select count(*) from auction_order where goods_id = $g1")[0]
    Report '第二段重跑不产生第二张订单（uk_goods 守卫）' ($oc4 -eq '1') "订单数=$oc4"
    $o4 = (Get-DbRow "select order_id from auction_order where goods_id = $g1")[0]
    Report '重跑后订单号不变（幂等返回存量）' ([string]$o4 -eq $orderIdG1) "order_id=$o4 期望=$orderIdG1"
    $tail2 = Get-Content -Path (Join-Path $repoRoot 'logs\livebid.log') -Tail 4000 -Encoding UTF8
    $idem = @($tail2 | Select-String -Pattern '重复创建命中幂等')
    Report '日志留下幂等命中痕迹' ($idem.Count -ge 1) "命中=$($idem.Count)"

    # ========================================================================
    # 场景 5：幂等
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景5 幂等 ----------'
    Start-Sleep -Seconds 3
    $s1 = (Get-GoodsRow $g1)[0]; $s2 = (Get-GoodsRow $g2)[0]; $s3 = (Get-GoodsRow $g3)[0]
    Report '重复扫描不改动终态（3/4/3）' (($s1 -eq '3') -and ($s2 -eq '4') -and ($s3 -eq '3')) "status=$s1/$s2/$s3"
    $cur = (Get-DbRow "select ifnull(current_goods_id, 'NULL') from live_room where room_id = $roomId")[0]
    Report '房间当前拍品仍指向 B' ([string]$cur -eq [string]$g4) "current_goods_id=$cur"

    $errAfter = if (Test-Path $errLog) { (Get-Item $errLog).Length } else { 0 }
    Report '全程 error.log 无增长' ($errAfter -eq $errBefore) "before=$errBefore after=$errAfter"
}
finally {
    if ($roomId) {
        Invoke-MySql "delete from auction_order where room_id = $roomId"
        Invoke-MySql "delete from bid_record where room_id = $roomId"
        Invoke-MySql "delete from auction_goods where room_id = $roomId"
    }
    if ($roomCode) { Invoke-MySql "delete from live_room where room_code = '$roomCode'" }
    foreach ($id in $goodsIds) { Invoke-Redis @('DEL', "bid:goods:$id", "bid:rank:$id") | Out-Null }
}

Write-Output ''
Write-Output "========== 落锤收尾 d3 冒烟：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
