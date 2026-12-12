# ============================================================================
# 阶段1-6 d2 冒烟：延时落锤调度（扫描器 + 第一段冻结）
#
# 验的是「到期 → 扫描器捞到 → Lua 冻结 → 回写快照」这条链路，
# 以及最容易出事的三件事：
#   1. 顺延中的拍品会被反复扫到，但绝不能被提前冻结（NOT_DUE 必须真的放行）；
#   2. 冻结后出价必被拒（热态键已删，一货不卖两人）；
#   3. 调度任务不能因一次异常被取消 —— @Scheduled 抛异常后不再入队，
#      所以最后再开一件拍品，确认调度器还活着。
#
# 【为什么断言终态 3/4 而不是中间态 2】
# d3 落地后第一段冻结成功会立刻接第二段，status=2 只是毫秒级的过渡态，
# 等几秒再读必然读到 3（成交）或 4（流拍）。这里验的仍是第一段的产物
# （快照回写、热态键删除、顺延计数），只是改用终态证明它确实走完了。
#
# 【为什么场景 1 要把 protectMillis 改成 0】
# 本场景要验的是「有人出价时的冻结链路」，不是顺延。duration 只有 2 秒，
# 出价必然落在 15 秒保护窗口内，不关掉顺延的话结束时刻会被推到 15 秒后，
# 所有断言的等待时间都要跟着漂。顺延由场景 3 黑盒覆盖（那里刻意保留真实配置）。
# 改热态是测试手段而非绕过校验：被验的 settle 根本不读 protectMillis。
#
# 【为什么四个场景串行而不是并行】
# 开拍有同房互斥（countBiddingByRoom 只数 status=1），上一件落锤之后
# 才能开下一件 —— 这正好也是真实主播的行为：落锤一件、再拍下一件。
# ============================================================================

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$repoRoot = Split-Path -Parent $PSScriptRoot
$root = 'http://localhost:8080'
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

# 取一行结果并按制表符切成数组。-N 让 mysql 不打表头、NULL 原样打成 "NULL"，
# 这样「无人出价时 top_user_id 为空」才能被断言成字符串而不是被悄悄跳过。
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

# 原样返回 redis-cli 的每一行。函数名不能叫 R —— PowerShell 里 r 是 Invoke-History 的别名。
function Invoke-Redis([string[]]$redisArgs) {
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & docker exec my-redis redis-cli @redisArgs 2>$null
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
function New-Goods([string]$title, [double]$startYuan, [double]$stepYuan, [int]$durationSec) {
    $g = (Invoke-Case POST "$root/goods" @{
            roomId = $script:roomId; goodsName = $title; startPrice = $startYuan
            stepPrice = $stepYuan; durationSeconds = $durationSec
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

# ---- 准备：商家 + 观众，一个房间开播 ------------------------------------------
$Anchor = New-Account 'smoke_settle_anchor' 1
$Aud    = New-Account 'smoke_settle_aud'    0
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '落锤调度冒烟间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = [long]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId)
$rs = Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token
if ($rs.Status -ne 200) { throw "开播失败 HTTP=$($rs.Status)" }

# error.log 只收 ERROR（logback 里用 LevelFilter 精确匹配），它无增长即「全程没有异常」。
$errLog = Join-Path $repoRoot 'logs\livebid-error.log'
$errBefore = if (Test-Path $errLog) { (Get-Item $errLog).Length } else { 0 }
Write-Output "准备  roomId=$roomId 主播=$($Anchor.UserId) 观众=$($Aud.UserId) error.log 基线=$errBefore 字节"

try {
    # ========================================================================
    # 场景 1：有人出价 → 到期落锤（成交）
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景1 有人出价 → 到期落锤成交 ----------'
    $a = New-Goods '落锤有人出价' 100.00 10.00 2
    $g1 = $a.GoodsId
    Invoke-Redis @('HSET', $a.Key, 'protectMillis', '0') | Out-Null
    $r = Bid $Aud.Token $g1 110
    Report '出价 110 成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code) 现价=$($r.Json.data.currentPrice)"

    Start-Sleep -Seconds 4     # 2 秒到期 + 1 秒扫描间隔 + 余量
    $row = Get-GoodsRow $g1
    Report '到期后 status=3（已成交）' ($row[0] -eq '3') "status=$($row[0])"
    Report '成交价回写为 110.00' ($row[1] -eq '110.00') "current_price=$($row[1])"
    Report '最高出价人回写为观众' ([string]$row[2] -eq [string]$Aud.UserId) "top_user_id=$($row[2]) 期望=$($Aud.UserId)"
    Report '出价次数回写为 1' ($row[3] -eq '1') "bid_count=$($row[3])"
    Report '顺延次数回写为 0' ($row[4] -eq '0') "extend_count=$($row[4])"
    Report '落锤时刻已写 actual_end_time' ($row[5] -ne 'NULL') "actual_end_time=$($row[5])"
    Report '最新出价时刻已写 top_bid_time' ($row[6] -ne 'NULL') "top_bid_time=$($row[6])"

    $ex = Get-RedisValue @('EXISTS', $a.Key)
    Report '热态键已被删除（冻结）' ($ex -eq '0') "EXISTS=$ex"
    $ttl = Get-RedisValue @('TTL', $a.RankKey)
    Report '排名键拿到过期时间（落锤后仍可展示榜单）' ([int]$ttl -gt 0) "TTL=$ttl"
    $card = Get-RedisValue @('ZCARD', $a.RankKey)
    Report '排名内容仍在' ($card -eq '1') "ZCARD=$card"

    # 冻结后热态已删，Lua 只能回「不在竞拍中」；service 按 DB status 改报 40906 已结束。
    $r = Bid $Aud.Token $g1 120
    Report '冻结后出价被拒 40906（已结束）' ($r.Status -eq 409 -and $r.Json.code -eq 40906) "HTTP=$($r.Status) code=$($r.Json.code)"

    # ========================================================================
    # 场景 2：无人出价 → 到期落锤（流拍）
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景2 无人出价 → 到期落锤流拍 ----------'
    $b = New-Goods '落锤无人出价' 100.00 10.00 10
    $g2 = $b.GoodsId

    Start-Sleep -Seconds 3
    $row = Get-GoodsRow $g2
    Report '未到期时 status 仍为 1' ($row[0] -eq '1') "status=$($row[0])"
    $notDue = (Get-DbRow "select if(planned_end_time > now(3), 1, 0) from auction_goods where goods_id = $g2")[0]
    Report '此刻确实还不满足扫描候选条件' ($notDue -eq '1') "planned_end_time 未到=$notDue"
    $ex = Get-RedisValue @('EXISTS', $b.Key)
    Report '未到期时热态键仍在' ($ex -eq '1') "EXISTS=$ex"

    Start-Sleep -Seconds 9     # 合计约 12 秒，已过 10 秒时长
    $row = Get-GoodsRow $g2
    Report '到期后 status=4（已流拍）' ($row[0] -eq '4') "status=$($row[0])"
    Report '无人出价时成交价=起拍价 100.00' ($row[1] -eq '100.00') "current_price=$($row[1])"
    Report '无人出价时 top_user_id 为 NULL' ($row[2] -eq 'NULL') "top_user_id=$($row[2])"
    Report '无人出价时 bid_count=0' ($row[3] -eq '0') "bid_count=$($row[3])"
    Report '无人出价时 top_bid_time 为 NULL（不是 1970 年）' ($row[6] -eq 'NULL') "top_bid_time=$($row[6])"
    $ex = Get-RedisValue @('EXISTS', $b.Key)
    Report '无人出价也照样冻结' ($ex -eq '0') "EXISTS=$ex"
    $ttl2 = Get-RedisValue @('TTL', $b.RankKey)
    Report '无人出价时不存在排名键（TTL=-2）' ($ttl2 -eq '-2') "TTL=$ttl2"

    # ========================================================================
    # 场景 3：顺延中被扫到 → NOT_DUE 放行 → 顺延结束后才冻结
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景3 顺延中被扫到但不冻结 ----------'
    $c = New-Goods '落锤顺延' 100.00 10.00 2
    $g3 = $c.GoodsId
    $t1 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
    $r = Bid $Aud.Token $g3 110
    $t2 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
    Report '临近结束的出价被接受' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
    $ext = Get-RedisValue @('HGET', $c.Key, 'extendCount')
    Report '顺延生效，extendCount=1' ($ext -eq '1') "extendCount=$ext"
    $endAfter = [long](Get-RedisValue @('HGET', $c.Key, 'endMillis'))
    # newEnd 必须是「受理时刻 + 保护窗口」，受理时刻落在 [t1, t2] 之间，故用区间夹逼。
    Report '结束时刻被推到 受理时刻+15s' ($endAfter -ge ($t1 + 15000 - 300) -and $endAfter -le ($t2 + 15000 + 300)) "end=$endAfter 允许区间=[$($t1 + 15000 - 300), $($t2 + 15000 + 300)]"

    Start-Sleep -Seconds 6     # planned_end_time 已过约 4 秒，扫描器每轮都会扫到它
    $row = Get-GoodsRow $g3
    Report '顺延中 status 仍为 1（没有被提前冻结）' ($row[0] -eq '1') "status=$($row[0])"
    $due = (Get-DbRow "select if(planned_end_time <= now(3), 1, 0) from auction_goods where goods_id = $g3")[0]
    Report '此刻它确实满足扫描候选条件（扫到了但 Lua 说未到期）' ($due -eq '1') "候选=$due"
    $ex = Get-RedisValue @('EXISTS', $c.Key)
    Report '顺延中热态键仍在' ($ex -eq '1') "EXISTS=$ex"

    Start-Sleep -Seconds 12    # 合计约 18 秒，已过顺延后的结束时刻
    $row = Get-GoodsRow $g3
    Report '顺延结束后 status=3（已成交）' ($row[0] -eq '3') "status=$($row[0])"
    Report '顺延次数回写为 1' ($row[4] -eq '1') "extend_count=$($row[4])"
    Report '成交价回写为 110.00' ($row[1] -eq '110.00') "current_price=$($row[1])"
    Report '出价次数回写为 1' ($row[3] -eq '1') "bid_count=$($row[3])"
    $ex = Get-RedisValue @('EXISTS', $c.Key)
    Report '顺延结束后热态键已删' ($ex -eq '0') "EXISTS=$ex"

    # ========================================================================
    # 场景 4：幂等 + 调度器仍然活着
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景4 幂等与调度器存活 ----------'
    Start-Sleep -Seconds 3     # 让扫描器再多跑几轮
    $s1 = (Get-GoodsRow $g1)[0]; $s2 = (Get-GoodsRow $g2)[0]; $s3 = (Get-GoodsRow $g3)[0]
    Report '重复扫描不改动终态（三件仍为 3/4/3）' (($s1 -eq '3') -and ($s2 -eq '4') -and ($s3 -eq '3')) "status=$s1/$s2/$s3"

    # 关键断言：@Scheduled 的任务一旦抛异常就会被取消且不再入队，
    # 所以再开一件新拍品 —— 它能落锤，才说明调度器此刻还在跑。
    $d = New-Goods '落锤存活探针' 100.00 10.00 2
    $g4 = $d.GoodsId
    Start-Sleep -Seconds 4
    $row = Get-GoodsRow $g4
    Report '末尾新拍品仍能正常落锤（调度任务没被异常取消）' ($row[0] -eq '4') "status=$($row[0])"

    $errAfter = if (Test-Path $errLog) { (Get-Item $errLog).Length } else { 0 }
    Report '全程 error.log 无增长' ($errAfter -eq $errBefore) "before=$errBefore after=$errAfter"
}
finally {
    # ---- 清理：放在 finally 里，中途失败也不会留下残留房间（w4 踩过）----------
    if ($roomId) {
        Invoke-MySql "delete from bid_record where room_id = $roomId"
        Invoke-MySql "delete from auction_goods where room_id = $roomId"
    }
    if ($roomCode) { Invoke-MySql "delete from live_room where room_code = '$roomCode'" }
    foreach ($id in $goodsIds) { Invoke-Redis @('DEL', "bid:goods:$id", "bid:rank:$id") | Out-Null }
}

Write-Output ''
Write-Output "========== 落锤调度 d2 冒烟：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
