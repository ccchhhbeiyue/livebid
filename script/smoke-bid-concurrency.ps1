# ============================================================================
# 阶段1-3/b5 并发原子性压测：虚拟线程同时出价
#
# 验三个不变量在并发下是否成立（这是验证性任务，不是开发任务）：
#   不双写最高价：N 个线程并发抢价后 Redis.count == status=1 流水条数、
#                 Redis.price == max(有效 bid_price)，且有效出价按 server_time 排序严格递增
#                 ——若 Lua 不原子，会出现两条同价都成功、或价格回退；
#   并发幂等：N 个线程共用同一个 requestId，只有 1 条流水、count 只 +1；
#   同价并发只成一条：N 个线程不同 requestId 出同一价，只 1 个成功（其余 40907）。
#
# 为什么断言对着 DB 与 Redis，而不是只看 HTTP 响应：
#   响应说"成功"不代表热态没被写坏——真正要守的是"落库的流水"与"Redis 热态"两条真相互相对得上。
#
# 为什么场景 1 要跑多轮：竞态是概率事件，单轮没撞上不代表不存在，多轮能显著提高命中率。
# ============================================================================

$ErrorActionPreference = 'Stop'
# 阶段5-4：Redis 容器名兼容两种形态——本地开发 my-redis / compose livebid-redis
$redisC = if ($env:LIVEBID_REDIS_CONTAINER) { $env:LIVEBID_REDIS_CONTAINER } elseif (& docker ps --filter 'name=^/livebid-redis$' --filter 'status=running' -q 2>$null) { 'livebid-redis' } else { 'my-redis' }
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$root = 'http://localhost:8080'
$stressSrc = 'C:\Users\ccc\Desktop\livebid\script\BidConcurrencyStress.java'

$javaExe = (Get-Command java -ErrorAction SilentlyContinue)
if ($javaExe) { $javaExe = $javaExe.Source } else { $javaExe = 'C:\Program Files\Java\jdk-21\bin\java.exe' }
if (-not (Test-Path $javaExe)) { throw "找不到 java 可执行文件：$javaExe" }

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
# 返回单个标量：SQL 里用 concat 拼成单列，避开多列 tab 解析。
function Invoke-MySqlScalar([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-N', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & $mysql @q 2>$null
    $ErrorActionPreference = $prevEap
    return ([string]($out | Where-Object { $_ -match '\S' } | Select-Object -First 1)).Trim()
}
function Get-RedisHash([string]$key, [string]$field) {
    $out = & docker exec $redisC redis-cli HGET $key $field 2>$null
    return ([string]$out).Trim()
}

function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'"
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}

# 建独立房间 + 拍品并开拍，返回拍品 id 与热态键。
# 每个场景都要自己的房间：一个房间同时只允许一件拍品在拍（GOODS_ROOM_BUSY），复用会互相干扰。
function New-Auction([string]$title, [double]$startYuan, [double]$stepYuan) {
    $r = Invoke-Case POST "$root/rooms" @{ roomTitle = $title } $Anchor.Token
    $roomCode = $r.Json.data
    if (-not $roomCode) { throw "建房失败：$title" }
    $roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
    $g = (Invoke-Case POST "$root/goods" @{
            roomId = $roomId; goodsName = $title; startPrice = $startYuan
            stepPrice = $stepYuan
        } $Anchor.Token).Json.data
    if (-not $g) { throw "挂拍品失败：$title" }
    Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
    $s = Invoke-Case POST "$root/goods/$g/start" $null $Anchor.Token
    if ($s.Status -ne 200) { throw "开拍失败：$title HTTP=$($s.Status) code=$($s.Json.code) msg=$($s.Json.msg)" }
    $script:roomIds += $roomId
    $script:roomCodes += $roomCode
    $script:goodsIds += $g
    return [pscustomobject]@{ GoodsId = $g; Key = "bid:goods:$g"; RoomId = $roomId }
}

# 跑一轮压测，把 STRESS 单行输出解析成哈希表。
function Run-Stress([string]$mode, [string]$goodsId, [int]$n, [long]$startFen, [long]$stepFen) {
    $out = & $javaExe $stressSrc $root $Aud.Token $goodsId $mode $n $startFen $stepFen 2>&1
    $line = ($out | Where-Object { $_ -match '^STRESS ' } | Select-Object -First 1)
    if (-not $line) { throw "压测无有效输出：$out" }
    $h = @{}
    foreach ($m in [regex]::Matches([string]$line, '(\w+)=(\S+)')) { $h[$m.Groups[1].Value] = $m.Groups[2].Value }
    # Write-Host 而非 Write-Output：Write-Output 会变成函数返回值的一部分，
    # 污染调用方拿到的哈希表（曾导致 accepted/low/dup 全为 0 的假象）。
    Write-Host "压测  $line"
    return $h
}

$roomIds = @(); $roomCodes = @(); $goodsIds = @()

# ---- 准备账号 ---------------------------------------------------------------
$Anchor = New-Account 'smoke_conc_anchor' 1   # 主播/卖家
$Aud    = New-Account 'smoke_conc_aud'    0   # 观众
Write-Output "准备  主播=$($Anchor.UserId) 观众=$($Aud.UserId) java=$javaExe"

# PS 5.1 不认 10000L 这种字面量后缀（会当成字符串），显式转 long。
$START_FEN = [long]10000   # 起拍价 100.00 元
$STEP_FEN  = [long]1000    # 加价幅度 10.00 元
$N         = 200      # 每轮并发线程数

# ============================================================================
# 场景 1：并发抢价（各自独立 requestId，价格各不相同且递增），连跑 3 轮
# ============================================================================
for ($round = 1; $round -le 3; $round++) {
    Write-Output ''
    Write-Output "---------- 场景1 第 $round 轮：$N 线程并发抢价（distinct）----------"
    $a = New-Auction "并发抢价拍品R$round" 100.00 10.00
    $g = $a.GoodsId; $key = $a.Key
    $s = Run-Stress 'distinct' $g $N $START_FEN $STEP_FEN

    $accepted = [int]$s['accepted']; $low = [int]$s['low']; $other = [int]$s['other']
    $dbValid  = [int](Invoke-MySqlScalar "select count(*) from bid_record where goods_id=$g and status=1")
    $dbReject = [int](Invoke-MySqlScalar "select count(*) from bid_record where goods_id=$g and status=0")
    $maxPrice = [long](Invoke-MySqlScalar "select ifnull(max(round(bid_price*100)),0) from bid_record where goods_id=$g and status=1")
    $rCount   = [long](Get-RedisHash $key 'count')
    $rPrice   = [long](Get-RedisHash $key 'price')

    # ---- 链校验：与时间无关的图校验 ----
    # server_time 由 DB 生成、是 insert 时刻，并发下插入顺序 != Redis 执行顺序，
    # 所以不能按时间排序核对 prev 链（串行的 b2 冒烟碰巧成立，并发就断）。
    # 正确做法：把 status=1 的行当成 prev→bid 的边，验它们构成一条从起拍价出发的单链。
    # 首条：prev 等于起拍价的行恰 1 条。
    $headCount = [int](Invoke-MySqlScalar "select count(*) from bid_record where goods_id=$g and status=1 and round(prev_price*100) = $START_FEN")
    # 悬空边：prev 既不是起拍价、也找不到任何有效出价的 bid 等于它。
    $dangling = [int](Invoke-MySqlScalar @"
select count(*) from bid_record r
where r.goods_id=$g and r.status=1
  and round(r.prev_price*100) <> $START_FEN
  and not exists (select 1 from bid_record p
                  where p.goods_id=$g and p.status=1
                    and round(p.bid_price*100) = round(r.prev_price*100))
"@)
    # 同一旧价被两次成功推进 —— Lua 不原子最直接的证据。
    $dupPrev = [int](Invoke-MySqlScalar @"
select count(*) from (select round(prev_price*100) as p from bid_record
                      where goods_id=$g and status=1 group by p having count(*) > 1) t
"@)
    # 严格递增：每条有效出价至少高出 prev 一个加价幅度。
    $stepViolated = [int](Invoke-MySqlScalar "select count(*) from bid_record where goods_id=$g and status=1 and round(bid_price*100) - round(prev_price*100) < $STEP_FEN")
    # 同价双成功：bid 出现重复。
    $dupBid = [int](Invoke-MySqlScalar "select count(*) - count(distinct round(bid_price*100)) from bid_record where goods_id=$g and status=1")
    # 观察项（不计断言）：按时间排序会断几处链 —— 并发下落库顺序与 Redis 执行顺序不一致的直接体现。
    $timeOrderBroken = [int](Invoke-MySqlScalar @"
select count(*) from (
  select round(prev_price*100) as p, lag(round(bid_price*100)) over (order by server_time, record_id) as prv
  from bid_record where goods_id=$g and status=1
) t where prv is not null and p <> prv
"@)
    $badReason = [int](Invoke-MySqlScalar "select count(*) from bid_record where goods_id=$g and status=0 and ifnull(reject_reason,'') <> 'PRICE_TOO_LOW'")

    Report "R$round 无异常响应（other=0）" ($other -eq 0) "other=$other"
    Report "R$round 接受数 == 有效流水条数" ($accepted -eq $dbValid) "accepted=$accepted dbValid=$dbValid"
    Report "R$round Redis.count == 有效流水条数" ($rCount -eq $dbValid) "redisCount=$rCount dbValid=$dbValid"
    Report "R$round Redis.price == max(有效出价)" ($rPrice -eq $maxPrice) "redisPrice=$rPrice maxDbPrice=$maxPrice"
    Report "R$round 链头恰 1 条（prev=起拍价）" ($headCount -eq 1) "head=$headCount"
    Report "R$round prev 链无悬空边（每条 prev 都接得上某条 bid）" ($dangling -eq 0) "悬空=$dangling"
    Report "R$round 同一旧价未被两次推进（Lua 原子）" ($dupPrev -eq 0) "重复prev=$dupPrev"
    Report "R$round 无同价双成功（bid 无重复）" ($dupBid -eq 0) "重复bid=$dupBid"
    Report "R$round 每条有效出价 >= prev + 步长" ($stepViolated -eq 0) "违例=$stepViolated"
    Write-Output "观察  R$round 按 server_time 排序的断链数=$timeOrderBroken（预期>0：并发下落库顺序≠Redis执行顺序，链校验不能靠时间排序）"
    Report "R$round 被拒数 == status=0 流水条数" ($low -eq $dbReject) "low=$low dbReject=$dbReject"
    Report "R$round 被拒原因全为 PRICE_TOO_LOW" ($badReason -eq 0) "异常原因=$badReason"
}

# ============================================================================
# 场景 2：并发幂等（$N 线程共用同一个 requestId）
# ============================================================================
Write-Output ''
Write-Output "---------- 场景2：$N 线程共用同一 requestId（并发幂等）----------"
$a = New-Auction '并发幂等拍品' 100.00 10.00
$g = $a.GoodsId; $key = $a.Key
# 压测程序在非 distinct 模式下所有线程都出 startPriceFen，所以这里必须传 11000（起拍价+一个步长），
# 传起拍价 10000 会被 Lua 的加价校验全部拒掉。
$s = Run-Stress 'sameRequestId' $g $N ([long]11000) $STEP_FEN

$accepted = [int]$s['accepted']; $dup = [int]$s['dup']; $other = [int]$s['other']
$reqId    = $s['requestId']
$dbValid  = [int](Invoke-MySqlScalar "select count(*) from bid_record where goods_id=$g and status=1")
$dbAllByReq = [int](Invoke-MySqlScalar "select count(*) from bid_record where request_id='$reqId'")
$rCount   = [long](Get-RedisHash $key 'count')
$rPrice   = [long](Get-RedisHash $key 'price')

Report '并发幂等：只有 1 条有效流水' ($dbValid -eq 1) "dbValid=$dbValid"
Report '并发幂等：该 requestId 全表仅 1 行（重复请求不落库）' ($dbAllByReq -eq 1) "rows=$dbAllByReq"
Report '并发幂等：Redis.count=1' ($rCount -eq 1) "count=$rCount"
Report '并发幂等：Redis.price=11000 分' ($rPrice -eq 11000) "price=$rPrice"
Report '并发幂等：恰 1 个被接受' ($accepted -eq 1) "accepted=$accepted"
Report "并发幂等：其余 $N-1 个判重复" ($dup -eq ($N - 1)) "dup=$dup"
Report '并发幂等：无异常响应（other=0）' ($other -eq 0) "other=$other"

# ============================================================================
# 场景 3：同价并发（$N 线程不同 requestId，出同一价 110.00）
# ============================================================================
Write-Output ''
Write-Output "---------- 场景3：$N 线程不同 requestId 出同一价（同价只成一条）----------"
$a = New-Auction '同价并发拍品' 100.00 10.00
$g = $a.GoodsId; $key = $a.Key
$s = Run-Stress 'same' $g $N ([long]11000) $STEP_FEN

$accepted = [int]$s['accepted']; $low = [int]$s['low']; $other = [int]$s['other']
$dbValid  = [int](Invoke-MySqlScalar "select count(*) from bid_record where goods_id=$g and status=1")
$dbReject = [int](Invoke-MySqlScalar "select count(*) from bid_record where goods_id=$g and status=0")
$badReason = [int](Invoke-MySqlScalar "select count(*) from bid_record where goods_id=$g and status=0 and ifnull(reject_reason,'') <> 'PRICE_TOO_LOW'")
$rCount   = [long](Get-RedisHash $key 'count')
$rPrice   = [long](Get-RedisHash $key 'price')

Report '同价并发：只 1 条有效流水' ($dbValid -eq 1) "dbValid=$dbValid"
Report '同价并发：恰 1 个被接受' ($accepted -eq 1) "accepted=$accepted"
Report "同价并发：其余 $N-1 个被拒 40907" ($low -eq ($N - 1)) "low=$low"
Report '同价并发：被拒条数 == status=0 流水条数' ($low -eq $dbReject) "low=$low dbReject=$dbReject"
Report '同价并发：被拒原因全为 PRICE_TOO_LOW' ($badReason -eq 0) "异常原因=$badReason"
Report '同价并发：Redis.count=1（未双写）' ($rCount -eq 1) "count=$rCount"
Report '同价并发：Redis.price=11000 分（未回退）' ($rPrice -eq 11000) "price=$rPrice"
Report '同价并发：无异常响应（other=0）' ($other -eq 0) "other=$other"

# ---- 清理：删业务数据与热态，保证可重复执行 ---------------------------------
Invoke-MySql "delete from bid_record where room_id in ($($roomIds -join ','))"
Invoke-MySql "delete from auction_goods where room_id in ($($roomIds -join ','))"
Invoke-MySql "delete from live_room where room_code in ($((($roomCodes | ForEach-Object { "'$_'" }) -join ',')))"
foreach ($id in $goodsIds) { & docker exec $redisC redis-cli DEL "bid:goods:$id" 2>$null | Out-Null }

# ---- 汇总 -------------------------------------------------------------------
Write-Output ''
Write-Output "========== 并发压测结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
