# ============================================================================
# 阶段1-4/c1 冒烟测试：出价排名 ZSet 由 Lua 原子维护
#
# 验的是"排名与价格推进在同一个原子操作里完成"这条链路：
#   开拍后排名键被清空（不残留上一次开播的排名）；
#   成功出价 → 该用户进 ZSet，score = 出价分；
#   同一用户再出更高价 → score 被覆盖（只保留最高出价），成员数不增加；
#   被拒的出价不进排名；
#   降序排名与 Redis 热态的最高价对得上（排名没有错位）。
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

# ZSet 读用单条命令，输出靠 -1/-2 之类参数区分不了，故统一走 redis-cli 的原始返回。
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

function Bid($token, $goodsId, $price) {
    $body = @{ bidPrice = $price; requestId = [guid]::NewGuid().ToString(); clientTime = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() }
    return Invoke-Case POST "$root/goods/$goodsId/bid" $body $token
}

$Anchor = New-Account 'smoke_rank_anchor' 1
$AudA   = New-Account 'smoke_rank_auda'   0
$AudB   = New-Account 'smoke_rank_audb'   0

$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '排名冒烟直播间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败' }
$roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
$g = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '排名冒烟拍品'; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token).Json.data
# g2 挂上但不开拍：用来验"拍品存在但无人出价"返回空列表
$g2 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '排名冒烟未开拍拍品'; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token).Json.data
if (-not $g -or -not $g2) { throw '挂拍品失败' }
Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
$s = Invoke-Case POST "$root/goods/$g/start" $null $Anchor.Token
if ($s.Status -ne 200) { throw "开拍失败 HTTP=$($s.Status) msg=$($s.Json.msg)" }

$key = "bid:goods:$g"; $rankKey = "bid:rank:$g"
Write-Output "准备  roomId=$roomId goodsId=$g 观众A=$($AudA.UserId) 观众B=$($AudB.UserId)"

# ---- 1 开拍后排名为空 -------------------------------------------------------
Report '开拍后排名键为空（不残留上次开播的排名）' ((Get-ZCard $rankKey) -eq '0') "ZCARD=$(Get-ZCard $rankKey)"

# ---- 2 成功出价进排名 -------------------------------------------------------
$r = Bid $AudA.Token $g 110
Report '观众A 出 110 成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "code=$($r.Json.code)"
Report '观众A 进排名，score=11000 分' ((Get-ZScore $rankKey $AudA.UserId) -eq '11000') "score=$(Get-ZScore $rankKey $AudA.UserId)"
Report '排名成员数=1' ((Get-ZCard $rankKey) -eq '1') "ZCARD=$(Get-ZCard $rankKey)"

$r = Bid $AudB.Token $g 120
Report '观众B 出 120 成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "code=$($r.Json.code)"
Report '观众B 进排名，score=12000 分' ((Get-ZScore $rankKey $AudB.UserId) -eq '12000') "score=$(Get-ZScore $rankKey $AudB.UserId)"
Report '排名成员数=2' ((Get-ZCard $rankKey) -eq '2') "ZCARD=$(Get-ZCard $rankKey)"

# ---- 3 同一用户再出更高价：覆盖而非新增 ------------------------------------
$r = Bid $AudA.Token $g 130
Report '观众A 出 130 成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "code=$($r.Json.code)"
Report '观众A 的 score 被覆盖为 13000' ((Get-ZScore $rankKey $AudA.UserId) -eq '13000') "score=$(Get-ZScore $rankKey $AudA.UserId)"
Report '成员数仍为 2（同一人只保留最高出价）' ((Get-ZCard $rankKey) -eq '2') "ZCARD=$(Get-ZCard $rankKey)"

# ---- 4 被拒的出价不进排名 ---------------------------------------------------
$r = Bid $AudB.Token $g 130      # 当前 130，需 >= 140
Report '观众B 出 130 被拒 40907' ($r.Status -eq 409 -and $r.Json.code -eq 40907) "code=$($r.Json.code)"
Report '被拒后观众B 的 score 不变（仍 12000）' ((Get-ZScore $rankKey $AudB.UserId) -eq '12000') "score=$(Get-ZScore $rankKey $AudB.UserId)"
Report '被拒后成员数仍为 2' ((Get-ZCard $rankKey) -eq '2') "ZCARD=$(Get-ZCard $rankKey)"

# ---- 5 降序排名与热态最高价对得上 -------------------------------------------
$rows = Get-ZRevRange $rankKey
# ZREVRANGE WITHSCORES 的输出是 member、score 交替的两行一组。
$top = @(); for ($i = 0; $i -lt $rows.Count; $i += 2) { $top += ,@($rows[$i], $rows[$i + 1]) }
Report '降序第一名是观众A（13000 分）' ($top.Count -eq 2 -and $top[0][0] -eq "$($AudA.UserId)" -and $top[0][1] -eq '13000') "第一名=$($top[0][0])/$($top[0][1])"
Report '降序第二名是观众B（12000 分）' ($top[1][0] -eq "$($AudB.UserId)" -and $top[1][1] -eq '12000') "第二名=$($top[1][0])/$($top[1][1])"
Report '排名最高分 == Redis 热态当前价' ($top[0][1] -eq (Get-RedisHash $key 'price')) "rankTop=$($top[0][1]) price=$(Get-RedisHash $key 'price')"
Report '排名最高分成员 == Redis 热态最高出价人' ($top[0][0] -eq (Get-RedisHash $key 'topUserId')) "rankTop=$($top[0][0]) topUserId=$(Get-RedisHash $key 'topUserId')"

# ---- 6 排名查询接口（c2 跨域昵称 + c3 接口契约）-----------------------------
# 不传令牌：GET /goods/** 在白名单内，匿名观众也能看排行榜。
$r = Invoke-Case GET "$root/goods/$g/rank?top=10" $null $null
$list = $r.Json.data
Report '匿名查排名返回 200' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
Report '排名共 2 条' ($list.Count -eq 2) "count=$($list.Count)"
Report '第 1 名 rank=1 且为观众A' ($list[0].rank -eq 1 -and $list[0].userId -eq $AudA.UserId) "rank=$($list[0].rank) userId=$($list[0].userId)"
Report '第 1 名金额 130.00 元' ([double]$list[0].bidPrice -eq 130) "bidPrice=$($list[0].bidPrice)"
Report '第 1 名昵称来自 user 域（跨域契约生效）' ($list[0].nickname -eq 'smoke_rank_auda') "nickname=$($list[0].nickname)"
Report '第 2 名 rank=2 且为观众B、金额 120.00' ($list[1].rank -eq 2 -and $list[1].userId -eq $AudB.UserId -and [double]$list[1].bidPrice -eq 120) "rank=$($list[1].rank) userId=$($list[1].userId) bidPrice=$($list[1].bidPrice)"
Report '第 2 名昵称正确' ($list[1].nickname -eq 'smoke_rank_audb') "nickname=$($list[1].nickname)"

$r = Invoke-Case GET "$root/goods/$g/rank?top=1" $null $null
Report 'top=1 只返回第一名' ($r.Json.data.Count -eq 1 -and $r.Json.data[0].rank -eq 1) "count=$($r.Json.data.Count)"

$r = Invoke-Case GET "$root/goods/$g/rank" $null $null
Report '不传 top 时默认取 10 名' ($r.Status -eq 200 -and $r.Json.data.Count -eq 2) "HTTP=$($r.Status) count=$($r.Json.data.Count)"

$r = Invoke-Case GET "$root/goods/$g/rank?top=0" $null $null
Report 'top=0 被拒 400（方法级校验生效）' ($r.Status -eq 400) "HTTP=$($r.Status) code=$($r.Json.code)"

$r = Invoke-Case GET "$root/goods/$g/rank?top=101" $null $null
Report 'top=101 超上界被拒 400' ($r.Status -eq 400) "HTTP=$($r.Status) code=$($r.Json.code)"

$r = Invoke-Case GET "$root/goods/$g2/rank" $null $null
Report '未开拍拍品返回空列表（200）' ($r.Status -eq 200 -and $r.Json.data.Count -eq 0) "HTTP=$($r.Status) count=$($r.Json.data.Count)"

$r = Invoke-Case GET "$root/goods/99999999/rank" $null $null
Report '不存在的拍品返回 404/40401' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 清理 -------------------------------------------------------------------
Invoke-MySql "delete from bid_record where room_id = $roomId"
Invoke-MySql "delete from auction_goods where room_id = $roomId"
Invoke-MySql "delete from live_room where room_code = '$roomCode'"
& docker exec $redisC redis-cli DEL $key $rankKey 2>$null | Out-Null

Write-Output ''
Write-Output "========== 排名冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
