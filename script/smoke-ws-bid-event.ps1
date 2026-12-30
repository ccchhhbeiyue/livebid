# ============================================================================
# 阶段1-5 w3 冒烟测试：出价事件与排名增量 diff
#
# 验的是「出价 → Lua 原子返回前后名次 → 算 diff → 发 Redis → 订阅 → WebSocket」整条链路。
# 场景刻意按名次变化的三种形态各走一遍：
#   A 首出价：原本不在榜（prevRank=-1），区间 [1,1]
#   B 首出价：插到 A 前面，区间 [1,2]（A 被挤到第 2）
#   A 反超：  从第 2 升到第 1，区间 [1,2]（B 降到第 2）
# 另外断言被拒的出价不产生任何推送 —— 推一条"有人出价失败"出去会让前端误以为价格变了。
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

function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'" | Out-Null
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}

function Bid($token, $goodsId, $price) {
    $body = @{ bidPrice = $price; requestId = [guid]::NewGuid().ToString(); clientTime = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() }
    return Invoke-Case POST "$root/goods/$goodsId/bid" $body $token
}

# ---- 准备：商家 + 两个观众，房间 + 拍品，开播开拍 ----------------------------
$Anchor = New-Account 'smoke_ev_anchor' 1
$AudA   = New-Account 'smoke_ev_auda'   0
$AudB   = New-Account 'smoke_ev_audb'   0

$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '事件冒烟间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = [long]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId)
$goodsId = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '事件冒烟拍品'; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token).Json.data
if (-not $goodsId) { throw '挂拍品失败，无法继续' }
Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
$r = Invoke-Case POST "$root/goods/$goodsId/start" $null $Anchor.Token
if ($r.Status -ne 200) { throw "开拍失败 HTTP=$($r.Status)" }
Write-Output "准备  roomId=$roomId goodsId=$goodsId / 观众A=$($AudA.UserId) 观众B=$($AudB.UserId)"

# ---- 1 后台起连接，收集 13 秒 ------------------------------------------------
$reportFile = Join-Path $env:TEMP 'livebid-ws-event.txt'
if (Test-Path $reportFile) { Remove-Item $reportFile -Force }
$javaArgs = @((Join-Path $scriptDir 'WsProbe.java'), $wsRoot, "$roomId", $reportFile, 'event', '10000')
$proc = Start-Process -FilePath 'java' -ArgumentList $javaArgs -PassThru -WindowStyle Hidden
Start-Sleep -Milliseconds 2500

# ---- 2 四次出价 + 一次被拒 ---------------------------------------------------
$r = Bid $AudA.Token $goodsId 110
Report 'A 首出价 110 成功' ($r.Status -eq 200) "HTTP=$($r.Status) current=$($r.Json.data.currentPrice)"
Start-Sleep -Milliseconds 300

$r = Bid $AudB.Token $goodsId 120
Report 'B 首出价 120 成功（插到 A 前面）' ($r.Status -eq 200) "HTTP=$($r.Status) current=$($r.Json.data.currentPrice)"
Start-Sleep -Milliseconds 300

$r = Bid $AudA.Token $goodsId 130
Report 'A 反超 130 成功（从第 2 升到第 1）' ($r.Status -eq 200) "HTTP=$($r.Status) current=$($r.Json.data.currentPrice)"
Start-Sleep -Milliseconds 300

$r = Bid $AudB.Token $goodsId 140
Report 'B 反超 140 成功' ($r.Status -eq 200) "HTTP=$($r.Status) current=$($r.Json.data.currentPrice)"
Start-Sleep -Milliseconds 300

$r = Bid $AudA.Token $goodsId 145
Report 'A 加价不足 145 被拒 40907' ($r.Status -eq 409 -and $r.Json.code -eq 40907) "code=$($r.Json.code)"

# ---- 3 收尾，读报告 ----------------------------------------------------------
$null = Wait-Process -Id $proc.Id -Timeout 30 -ErrorAction SilentlyContinue
if (-not $proc.HasExited) { Stop-Process -Id $proc.Id -Force }
if (-not (Test-Path $reportFile)) { throw '探测程序没有产出报告' }
$report = [System.IO.File]::ReadAllText($reportFile, [System.Text.Encoding]::UTF8)

$events = @()
foreach ($line in ($report -split "`n")) {
    if ($line -match '^收到\s+(\{.*\})\s*$') {
        $events += ($Matches[1] | ConvertFrom-Json)
    }
}
Write-Output "  收到消息共 $($events.Count) 条："
foreach ($e in $events) { Write-Output "    $($e | ConvertTo-Json -Depth 6 -Compress)" }

$connected = @($events | Where-Object { $_.type -eq 'connected' })
$bids = @($events | Where-Object { $_.type -eq 'bid' })

Report '连接建立时收到 connected' ($connected.Count -eq 1) "connected 条数=$($connected.Count)"
Report '四次成功出价各推一条 bid 事件' ($bids.Count -eq 4) "bid 条数=$($bids.Count)"
Report '被拒的出价不产生事件' ($bids.Count -eq 4) "被拒后仍只有 4 条"

if ($bids.Count -eq 4) {
    $e1 = $bids[0]; $e2 = $bids[1]; $e3 = $bids[2]; $e4 = $bids[3]

    # 事件公共字段
    Report '事件 roomId 正确' ($e1.roomId -eq $roomId) "roomId=$($e1.roomId)"
    Report '事件 goodsId 正确' ($e1.goodsId -eq $goodsId) "goodsId=$($e1.goodsId)"
    Report '事件带 endTimeMillis' ($e1.endTimeMillis -gt 0) "endTimeMillis=$($e1.endTimeMillis)"

    # 事件1：A 新入榜，区间 [1,1]
    Report '事件1 bidderId=A' ($e1.bidderId -eq $AudA.UserId) "bidderId=$($e1.bidderId)"
    Report '事件1 currentPrice=110 且 bidCount=1' ([double]$e1.currentPrice -eq 110 -and $e1.bidCount -eq 1) "price=$($e1.currentPrice) count=$($e1.bidCount)"
    Report '事件1 区间 from=1 to=1（新入榜且榜单只有 1 人）' ($e1.rankDiff.from -eq 1 -and $e1.rankDiff.to -eq 1) "from=$($e1.rankDiff.from) to=$($e1.rankDiff.to)"
    Report '事件1 区间只含 A 一条' ($e1.rankDiff.entries.Count -eq 1 -and $e1.rankDiff.entries[0].userId -eq $AudA.UserId) "entries=$($e1.rankDiff.entries.Count)"

    # 事件2：B 新入榜插到第 1，A 降到第 2
    Report '事件2 bidderId=B' ($e2.bidderId -eq $AudB.UserId) "bidderId=$($e2.bidderId)"
    Report '事件2 区间 from=1 to=2' ($e2.rankDiff.from -eq 1 -and $e2.rankDiff.to -eq 2) "from=$($e2.rankDiff.from) to=$($e2.rankDiff.to)"
    Report '事件2 第 1 名是 B、第 2 名是 A' ($e2.rankDiff.entries[0].userId -eq $AudB.UserId -and $e2.rankDiff.entries[1].userId -eq $AudA.UserId) "entries=$($e2.rankDiff.entries.Count)"

    # 事件3：A 从第 2 升到第 1
    Report '事件3 bidderId=A 且 bidCount=3' ($e3.bidderId -eq $AudA.UserId -and $e3.bidCount -eq 3) "bidderId=$($e3.bidderId) count=$($e3.bidCount)"
    Report '事件3 区间 from=1 to=2（原第 2 名升到第 1）' ($e3.rankDiff.from -eq 1 -and $e3.rankDiff.to -eq 2) "from=$($e3.rankDiff.from) to=$($e3.rankDiff.to)"
    Report '事件3 第 1 名是 A、第 2 名是 B' ($e3.rankDiff.entries[0].userId -eq $AudA.UserId -and $e3.rankDiff.entries[1].userId -eq $AudB.UserId) "entries=$($e3.rankDiff.entries.Count)"

    # 事件4：B 反超
    Report '事件4 第 1 名是 B、第 2 名是 A' ($e4.rankDiff.entries[0].userId -eq $AudB.UserId -and $e4.rankDiff.entries[1].userId -eq $AudA.UserId) "entries=$($e4.rankDiff.entries.Count)"

    # 条目自身的一致性
    $rankOk = $true; $nickOk = $true
    foreach ($e in $bids) {
        $d = $e.rankDiff
        if ($d.entries.Count -ne ($d.to - $d.from + 1)) { $rankOk = $false }
        for ($i = 0; $i -lt $d.entries.Count; $i++) {
            if ($d.entries[$i].rank -ne ($d.from + $i)) { $rankOk = $false }
            if ($d.entries[$i].nickname -like '用户*') { $nickOk = $false }
        }
    }
    Report '每个区间的 entries 长度与 from/to 一致且 rank 连续' $rankOk '逐条核对'
    Report '昵称来自 user 域（不是占位串）' $nickOk '逐条核对'
    Report '每次事件的第一名都是本次出价人' (($bids | Where-Object { $_.rankDiff.entries[0].userId -eq $_.bidderId }).Count -eq 4) '逐条核对'

    # 与 REST 排行榜对账：推送的最终榜单应与接口一致
    $rest = (Invoke-Case GET "$root/goods/$goodsId/rank?top=10" $null $null).Json.data
    $restIds = @($rest | ForEach-Object { $_.userId })
    $pushIds = @($e4.rankDiff.entries | ForEach-Object { $_.userId })
    Report '推送的榜单与 REST 排行榜顺序一致' (($restIds -join ',') -eq ($pushIds -join ',')) "REST=$($restIds -join ',') 推送=$($pushIds -join ',')"
    Report '推送的最高价与 REST 排行榜首名金额一致' ([double]$rest[0].bidPrice -eq [double]$e4.rankDiff.entries[0].bidPrice) "REST=$($rest[0].bidPrice) 推送=$($e4.rankDiff.entries[0].bidPrice)"
}

# ---- 清理 --------------------------------------------------------------------
Invoke-MySql "delete from bid_record where room_id=$roomId" | Out-Null
Invoke-MySql "delete from auction_goods where room_id=$roomId" | Out-Null
Invoke-MySql "delete from live_room where room_code='$roomCode'" | Out-Null
& docker exec $redisC redis-cli DEL "bid:goods:$goodsId" "bid:rank:$goodsId" 2>$null | Out-Null

Write-Output ''
Write-Output "汇总  通过=$pass  失败=$fail"
if ($fail -gt 0) { exit 1 }
