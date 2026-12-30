# ============================================================================
# 阶段1-4/c4 冒烟测试：多用户并发下排名与热态、流水三方对账
#
# 验的是"排名与价格推进同处一个 Lua 原子操作"这条结论在真实并发下成立：
#   5 个观众、200 个虚拟线程同时抢价（distinct 模式，价格各异）；
#   压测结束后把三方摆在一起核对 ——
#     Redis 排名 ZSet  ↔  Redis 热态（price / topUserId）  ↔  MySQL bid_record。
#   若排名是 Java 侧"先 FCALL 再 ZADD"写的，并发下就可能出现
#   "价格更高的人排在后面"或"ZSet 里的人数与落库人数对不上"。
#
# 不写死"排名恰好 5 人"：某个用户的出价可能全被拒，
# 正确的不变量是「ZSet 成员 == bid_record 里 status=1 的出价人集合」。
# ============================================================================

$ErrorActionPreference = 'Stop'
# 阶段5-4：Redis 容器名兼容两种形态——本地开发 my-redis / compose livebid-redis
$redisC = if ($env:LIVEBID_REDIS_CONTAINER) { $env:LIVEBID_REDIS_CONTAINER } elseif (& docker ps --filter 'name=^/livebid-redis$' --filter 'status=running' -q 2>$null) { 'livebid-redis' } else { 'my-redis' }
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$root = 'http://localhost:8080'
$stressJava = 'C:\Users\ccc\Desktop\livebid\script\BidConcurrencyStress.java'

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
function Invoke-MySqlQuery([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-N', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & $mysql @q 2>$null
    $ErrorActionPreference = $prevEap
    return $out
}

function Get-ZScore([string]$key, [string]$member) {
    $out = & docker exec $redisC redis-cli ZSCORE $key $member 2>$null
    return ([string]$out).Trim()
}
function Get-ZCard([string]$key) {
    $out = & docker exec $redisC redis-cli ZCARD $key 2>$null
    return ([string]$out).Trim()
}
function Get-ZRevRange([string]$key) {
    $out = & docker exec $redisC redis-cli ZREVRANGE $key 0 -1 WITHSCORES 2>$null
    return $out | Where-Object { $_ -match '\S' } | ForEach-Object { ([string]$_).Trim() }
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

# 压测结果必须是单行 key=value；用 Write-Host 打印，
# 否则这行会混进函数返回值、污染调用方的哈希表（b5 踩过的坑）。
function Run-Stress([string]$tokensCsv, $goodsId, [string]$mode, [int]$concurrency, [long]$startFen, [long]$stepFen) {
    $out = & java $stressJava $root $tokensCsv $goodsId $mode $concurrency $startFen $stepFen 2>&1
    $line = $out | Where-Object { $_ -like 'STRESS*' } | Select-Object -First 1
    if (-not $line) { Write-Host "压测无输出：$out"; throw '压测程序未返回 STRESS 行' }
    Write-Host "压测  $line"
    $h = @{}
    foreach ($kv in ($line -split ' ')) {
        if ($kv -match '=') { $p = $kv -split '='; $h[$p[0]] = $p[1] }
    }
    return $h
}

# ---- 准备：主播 + 5 个观众 --------------------------------------------------
$Anchor = New-Account 'smoke_rankc_anchor' 1
$auds = @()
for ($i = 1; $i -le 5; $i++) { $auds += (New-Account "smoke_rankc_aud$i" 0) }
$tokensCsv = ($auds | ForEach-Object { $_.Token }) -join ','

$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '排名并发冒烟直播间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败' }
$roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
$g = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '排名并发冒烟拍品'; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token).Json.data
if (-not $g) { throw '挂拍品失败' }
Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
$s = Invoke-Case POST "$root/goods/$g/start" $null $Anchor.Token
if ($s.Status -ne 200) { throw "开拍失败 HTTP=$($s.Status) msg=$($s.Json.msg)" }

$key = "bid:goods:$g"; $rankKey = "bid:rank:$g"
Write-Output "准备  roomId=$roomId goodsId=$g 观众数=$($auds.Count)"

# ---- 1 并发压测：5 个观众交叉出价，200 并发，价格各不相同 -------------------
$st = Run-Stress $tokensCsv $g 'distinct' 200 ([long]10000) ([long]1000)
Report '压测无异常请求（other=0）' ($st['other'] -eq '0') "accepted=$($st['accepted']) low=$($st['low']) dup=$($st['dup']) other=$($st['other'])"
Report '压测确有成交（accepted>0）' ([int]$st['accepted'] -gt 0) "accepted=$($st['accepted'])"

# ---- 2 排名成员数 == 落库的有效出价人数 ------------------------------------
$dbUserCount = [int]((Invoke-MySqlQuery "select count(distinct user_id) from bid_record where goods_id=$g and status=1").Trim())
$zcard = [int](Get-ZCard $rankKey)
Report 'ZSet 成员数 == bid_record 有效出价人数' ($zcard -eq $dbUserCount) "ZCARD=$zcard dbUsers=$dbUserCount"

# ---- 3 排名与热态一致（无错位）---------------------------------------------
$rows = Get-ZRevRange $rankKey
$top = @(); for ($i = 0; $i -lt $rows.Count; $i += 2) { $top += ,@($rows[$i], $rows[$i + 1]) }
$redisPrice = Get-RedisHash $key 'price'
$redisTopUser = Get-RedisHash $key 'topUserId'
Report '排名最高分 == Redis 热态当前价' ($top[0][1] -eq $redisPrice) "rankTop=$($top[0][1]) price=$redisPrice"
Report '排名第一名 == Redis 热态最高出价人' ($top[0][0] -eq $redisTopUser) "rankTop=$($top[0][0]) topUserId=$redisTopUser"

# ---- 4 排名降序严格递减（无并列）-------------------------------------------
$strict = $true
for ($i = 1; $i -lt $top.Count; $i++) {
    if ([long]$top[$i][1] -ge [long]$top[$i - 1][1]) { $strict = $false }
}
Report '排名按出价严格降序、无并列' $strict "成员数=$($top.Count)"

# ---- 5 逐用户对账：ZSCORE == 该用户落库的最高出价 --------------------------
$mismatch = 0; $checked = 0
$dbRows = Invoke-MySqlQuery "select user_id, round(max(bid_price)*100) from bid_record where goods_id=$g and status=1 group by user_id"
foreach ($line in ($dbRows | Where-Object { $_ -match '\S' })) {
    $parts = $line -split "`t"
    $uid = $parts[0].Trim(); $maxFen = $parts[1].Trim()
    $z = Get-ZScore $rankKey $uid
    $checked++
    if ($z -ne $maxFen) { $mismatch++; Write-Output "      对账不符 userId=$uid ZSCORE=$z DB最高=$maxFen" }
}
Report '每个出价人的 ZSCORE == 其落库最高出价（分）' ($mismatch -eq 0 -and $checked -eq $dbUserCount) "核对人数=$checked 不符=$mismatch"

# ---- 6 排名接口与 ZSet 一致 -------------------------------------------------
$r = Invoke-Case GET "$root/goods/$g/rank?top=100" $null $null
$list = $r.Json.data
Report '排名接口条数 == ZSet 成员数' ($r.Status -eq 200 -and $list.Count -eq $zcard) "HTTP=$($r.Status) 接口=$($list.Count) ZCARD=$zcard"
$orderOk = $true
for ($i = 0; $i -lt $list.Count; $i++) {
    if ("$($list[$i].userId)" -ne $top[$i][0] -or $list[$i].rank -ne ($i + 1)) { $orderOk = $false }
}
Report '排名接口顺序与 ZSet 完全一致、rank 连续' $orderOk "条数=$($list.Count)"
Report '接口第一名金额 == Redis 热态当前价（元）' ([math]::Abs([double]$list[0].bidPrice * 100 - [double]$redisPrice) -lt 0.5) "接口=$($list[0].bidPrice) Redis=$redisPrice 分"
$nickOk = $true
foreach ($item in $list) { if (-not $item.nickname -or $item.nickname -notlike 'smoke_rankc_aud*') { $nickOk = $false } }
Report '每条昵称都来自 user 域（非占位串）' $nickOk "条数=$($list.Count)"

# ---- 清理 -------------------------------------------------------------------
Invoke-MySql "delete from bid_record where room_id = $roomId"
Invoke-MySql "delete from auction_goods where room_id = $roomId"
Invoke-MySql "delete from live_room where room_code = '$roomCode'"
& docker exec $redisC redis-cli DEL $key $rankKey 2>$null | Out-Null

Write-Output ''
Write-Output "========== 排名并发 c4 冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
