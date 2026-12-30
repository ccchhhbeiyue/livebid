# ============================================================================
# 阶段1-3/b2 冒烟测试：出价最小闭环
#
# 验的是"开拍播种热态 → 观众出价 → Lua 原子推进 → 写流水"这条链路：
#   开拍后 Redis 热态被播种（price=起拍价分 / step / count=0）；
#   出价资格只认观众（商家/运营一律 403）；
#   合法加价被接受并单调推进当前价、出价次数递增；
#   加价不足 409/40907；未开拍拍品 409/40905；已过期拍品 409/40906；不存在拍品 404/40401；
#   bid_record 落有效流水，prev_price 构成可校验的链（每条 prev = 上一条 bid，首条 = 起拍价）；
#   竞拍中冷快照 current_price / bid_count 不回写（方案A：权威在 Redis，落锤才回写）。
#
# HttpClient 而非 Invoke-WebRequest：PS 5.1 收 401/4xx 会把正文交给认证模块消费掉读出 0 字节。
# 角色怎么来：注册接口没有 role 字段，由脚本改库模拟"后台授权"，改完重新登录领新令牌。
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
function Invoke-MySqlQuery([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-N', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & $mysql @q 2>$null
    $ErrorActionPreference = $prevEap
    return $out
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

# ---- 准备：四个账号 ---------------------------------------------------------
$Anchor = New-Account 'smoke_bid_anchor' 1   # 主播/卖家
$AudA   = New-Account 'smoke_bid_auda'   0   # 观众A
$AudB   = New-Account 'smoke_bid_audb'   0   # 观众B
$Op     = New-Account 'smoke_bid_op'     2   # 运营（验非观众 403）

# ---- 准备：主房间 + 两个拍品，开播，开拍 g1 ---------------------------------
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '出价冒烟直播间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
$g1 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '出价冒烟拍品1'; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token).Json.data
$g2 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '出价冒烟拍品2'; startPrice = 200.00; stepPrice = 20.00 } $Anchor.Token).Json.data
if (-not $g1 -or -not $g2) { throw '挂拍品失败，无法继续' }
Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
$r = Invoke-Case POST "$root/goods/$g1/start" $null $Anchor.Token
Report '开拍 g1 成功（触发 Redis 热态播种）' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
Write-Output "准备  roomCode=$roomCode roomId=$roomId g1=$g1 g2=$g2 / 主播=$($Anchor.UserId) 观众A=$($AudA.UserId) 观众B=$($AudB.UserId)"

# ---- 1 开播后热态播种正确 ---------------------------------------------------
$key1 = "bid:goods:$g1"
Report 'Redis 热态已播种 price=起拍价(10000分)' ((Get-RedisHash $key1 'price') -eq '10000') "price=$(Get-RedisHash $key1 'price')"
Report 'Redis 热态已播种 step=步长(1000分)'    ((Get-RedisHash $key1 'step') -eq '1000')  "step=$(Get-RedisHash $key1 'step')"
Report 'Redis 热态已播种 count=0'              ((Get-RedisHash $key1 'count') -eq '0')    "count=$(Get-RedisHash $key1 'count')"

# ---- 2 出价主链路：合法加价推进、加价不足被拒 -------------------------------
$r = Bid $AudA.Token $g1 110
Report '观众A 首次加价 110 成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and [double]$r.Json.data.currentPrice -eq 110 -and $r.Json.data.bidCount -eq 1) "current=$($r.Json.data.currentPrice) count=$($r.Json.data.bidCount)"
$r = Bid $AudA.Token $g1 115
Report '加价不足 115（需≥120）被拒 40907' ($r.Status -eq 409 -and $r.Json.code -eq 40907) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"
$r = Bid $AudB.Token $g1 120
Report '观众B 加价 120 成功 count=2' ($r.Status -eq 200 -and [double]$r.Json.data.currentPrice -eq 120 -and $r.Json.data.bidCount -eq 2) "current=$($r.Json.data.currentPrice) count=$($r.Json.data.bidCount)"
$r = Bid $AudA.Token $g1 125
Report '加价不足 125（需≥130）被拒 40907' ($r.Status -eq 409 -and $r.Json.code -eq 40907) "code=$($r.Json.code)"
$r = Bid $AudB.Token $g1 130
Report '观众B 加价 130 成功 count=3' ($r.Status -eq 200 -and [double]$r.Json.data.currentPrice -eq 130 -and $r.Json.data.bidCount -eq 3) "current=$($r.Json.data.currentPrice) count=$($r.Json.data.bidCount)"

# ---- 3 出价资格闸门：商家/运营一律 403 --------------------------------------
$r = Bid $Anchor.Token $g1 200
Report '商家出价被拒（只有观众可出价）' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"
$r = Bid $Op.Token $g1 200
Report '运营出价被拒（只有观众可出价）' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 4 状态归因：未开拍 40905 / 不存在 40401 --------------------------------
$r = Bid $AudA.Token $g2 210
Report '对未开拍拍品 g2 出价被拒 40905' ($r.Status -eq 409 -and $r.Json.code -eq 40905) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Bid $AudA.Token 99999999 210
Report '对不存在拍品出价返回 404/40401' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 5 已过期 40906：另建房间 + 拍品，白盒把 endMillis 改到过去 -----------
# 新规则不再有 durationSeconds（开拍即 30s 首手窗口）；白盒改热态 endMillis 造"已过期"，
# 无论落锤扫描是否已先冻结，迟到出价都回 40906（热态过期→Lua ENDED / 已落锤→按 DB 状态翻译）。
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '出价过期冒烟房间' } $Anchor.Token
$roomCode2 = $r.Json.data
$roomId2 = (Invoke-Case GET "$root/rooms/$roomCode2" $null $null).Json.data.roomId
$g3 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId2; goodsName = '过期冒烟拍品'; startPrice = 50.00; stepPrice = 5.00 } $Anchor.Token).Json.data
Invoke-Case POST "$root/rooms/$roomCode2/start" $null $Anchor.Token | Out-Null
Invoke-Case POST "$root/goods/$g3/start" $null $Anchor.Token | Out-Null
$g3Past = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() - 1000
& docker exec $redisC redis-cli HSET "bid:goods:$g3" endMillis $g3Past 2>$null | Out-Null
$r = Bid $AudA.Token $g3 55
Report '对已过期拍品出价被拒 40906' ($r.Status -eq 409 -and $r.Json.code -eq 40906) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"

# ---- 6 流水落库 + prev_price 链式校验 ---------------------------------------
$cnt = [int]((Invoke-MySqlQuery "select count(*) from bid_record where goods_id=$g1 and status=1").Trim())
Report '有效流水落库 3 条（status=1；被拒的另落 status=0，见 smoke-bid-reject.ps1）' ($cnt -eq 3) "count=$cnt"
$rows = Invoke-MySqlQuery "select bid_price, prev_price from bid_record where goods_id=$g1 and status=1 order by server_time, record_id"
$expectedPrev = 100.0; $chainOk = $true; $n = 0
foreach ($line in ($rows | Where-Object { $_ -match '\S' })) {
    $parts = $line -split "`t"; $n++
    $bid = [double]$parts[0]; $prev = [double]$parts[1]
    if ([math]::Abs($prev - $expectedPrev) -gt 0.001) { $chainOk = $false }
    $expectedPrev = $bid
}
Report 'prev_price 链式校验（首条 prev=起拍价，其后 prev=上一条 bid）' ($chainOk -and $n -eq 3) "行数=$n 链完整=$chainOk"

# ---- 7 Redis 热态已推进 / 冷快照未回写（方案A）-----------------------------
Report 'Redis 热态 price 推进到 13000 分' ((Get-RedisHash $key1 'price') -eq '13000') "price=$(Get-RedisHash $key1 'price')"
Report 'Redis 热态 count=3'               ((Get-RedisHash $key1 'count') -eq '3')    "count=$(Get-RedisHash $key1 'count')"
$d = (Invoke-Case GET "$root/goods/$g1" $null $null).Json.data
Report '竞拍中冷快照 current_price 不回写（仍=起拍价）' ([double]$d.currentPrice -eq [double]$d.startPrice) "current=$($d.currentPrice) start=$($d.startPrice)"
Report '竞拍中冷快照 bid_count 不回写（仍=0）' ($d.bidCount -eq 0) "bidCount=$($d.bidCount)"

# ---- 清理：删业务数据与热态，保证可重复执行 ---------------------------------
Invoke-MySql "delete from bid_record where room_id in ($roomId, $roomId2)"
Invoke-MySql "delete from auction_goods where room_id in ($roomId, $roomId2)"
Invoke-MySql "delete from live_room where room_code in ('$roomCode', '$roomCode2')"
& docker exec $redisC redis-cli DEL $key1 "bid:goods:$g3" 2>$null | Out-Null

# ---- 汇总 -------------------------------------------------------------------
Write-Output ''
Write-Output "========== 出价冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
