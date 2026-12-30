# ============================================================================
# 阶段1-3/b4 冒烟测试：被拒的出价也落库（归因与落库完善）
#
# 验的是"被拒也落 status=0 流水，且落得对"这条链路：
#   落库范围：只有到达 FCALL 被 Lua 拒绝的三种（40905/40906/40907）才落；
#             403 越权 / 404 不存在 / 40908 重复 一律不落（理由见 BidServiceImpl.recordRejected）；
#   reject_reason 与 Lua 拒绝码一一对应（PRICE_TOO_LOW / STATUS_NOT_ALLOW / ENDED）；
#   prev_price 记"被拒那一刻的当前价"，STATUS_NOT_ALLOW 无当前价故为 NULL；
#   被拒不推进热态（price/count 只随被接受的出价推进）；
#   链校验仍只走 status=1（被拒行不构成链的一环）；
#   被拒路径撞 uk_request_id（SETNX 丢键后）判 40908，与有效路径的 DB 兜底一致。
#
# HttpClient 而非 Invoke-WebRequest：PS 5.1 收 4xx 会把正文交给认证模块消费掉读出 0 字节。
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
function Get-RedisRaw([string[]]$redisArgs) {
    $out = & docker exec $redisC redis-cli @redisArgs 2>$null
    return ([string]$out).Trim()
}
function Get-Count([string]$sql) { return [int]((Invoke-MySqlQuery $sql).Trim()) }

function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'"
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}

# 显式携带 requestId 出价（幂等与"撞唯一键"用例要精确控制幂等号）
function BidWithReq($token, $goodsId, $price, $requestId) {
    $body = @{ bidPrice = $price; requestId = $requestId; clientTime = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() }
    return Invoke-Case POST "$root/goods/$goodsId/bid" $body $token
}

# ---- 准备：主播 + 观众A/B + 运营；房间 + g1(开拍)/g2(未开拍)；另一房间 + g3(白盒过期) ----
$Anchor = New-Account 'smoke_rej_anchor' 1
$AudA   = New-Account 'smoke_rej_auda'   0
$AudB   = New-Account 'smoke_rej_audb'   0
$Op     = New-Account 'smoke_rej_op'     2

$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '被拒落库冒烟直播间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
$g1 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '被拒冒烟拍品1'; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token).Json.data
$g2 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '被拒冒烟拍品2'; startPrice = 200.00; stepPrice = 20.00 } $Anchor.Token).Json.data
if (-not $g1 -or -not $g2) { throw '挂拍品失败，无法继续' }
Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
Invoke-Case POST "$root/goods/$g1/start" $null $Anchor.Token | Out-Null

$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '被拒过期冒烟房间' } $Anchor.Token
$roomCode2 = $r.Json.data
$roomId2 = (Invoke-Case GET "$root/rooms/$roomCode2" $null $null).Json.data.roomId
$g3 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId2; goodsName = '被拒过期拍品'; startPrice = 50.00; stepPrice = 5.00 } $Anchor.Token).Json.data
Invoke-Case POST "$root/rooms/$roomCode2/start" $null $Anchor.Token | Out-Null
Invoke-Case POST "$root/goods/$g3/start" $null $Anchor.Token | Out-Null

$key1 = "bid:goods:$g1"
$R1 = [guid]::NewGuid().ToString(); $R2 = [guid]::NewGuid().ToString()
$R3 = [guid]::NewGuid().ToString(); $R4 = [guid]::NewGuid().ToString()
$R5 = [guid]::NewGuid().ToString(); $R6 = [guid]::NewGuid().ToString()
$R7 = [guid]::NewGuid().ToString(); $R8 = [guid]::NewGuid().ToString()
$R9 = [guid]::NewGuid().ToString()
Write-Output "准备  roomId=$roomId g1=$g1 g2=$g2 roomId2=$roomId2 g3=$g3 / 主播=$($Anchor.UserId) 观众A=$($AudA.UserId) 观众B=$($AudB.UserId) 运营=$($Op.UserId)"

# ---- 1 g1 出价主链路：2 次成功 + 2 次加价不足被拒 ---------------------------
$r = BidWithReq $AudA.Token $g1 110 $R1
Report '观众A 出价 110 成功' ($r.Status -eq 200 -and [double]$r.Json.data.currentPrice -eq 110 -and $r.Json.data.bidCount -eq 1) "current=$($r.Json.data.currentPrice) count=$($r.Json.data.bidCount)"
$r = BidWithReq $AudA.Token $g1 115 $R2
Report '观众A 出价 115 被拒 40907（需≥120）' ($r.Status -eq 409 -and $r.Json.code -eq 40907) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = BidWithReq $AudB.Token $g1 120 $R3
Report '观众B 出价 120 成功 count=2' ($r.Status -eq 200 -and [double]$r.Json.data.currentPrice -eq 120 -and $r.Json.data.bidCount -eq 2) "current=$($r.Json.data.currentPrice) count=$($r.Json.data.bidCount)"
$r = BidWithReq $AudA.Token $g1 125 $R4
Report '观众A 出价 125 被拒 40907（需≥130）' ($r.Status -eq 409 -and $r.Json.code -eq 40907) "code=$($r.Json.code)"

# ---- 2 g1 被拒也落库：status=0 两条、原因与 prev 正确、不推进热态 ------------
$valid = Get-Count "select count(*) from bid_record where goods_id=$g1 and status=1"
Report 'g1 有效流水 status=1 两条' ($valid -eq 2) "count=$valid"
$rej = Get-Count "select count(*) from bid_record where goods_id=$g1 and status=0"
Report 'g1 被拒流水 status=0 两条' ($rej -eq 2) "count=$rej"
$reasons = @(Invoke-MySqlQuery "select reject_reason from bid_record where goods_id=$g1 and status=0 order by server_time, record_id" | Where-Object { $_ -match '\S' })
Report '被拒两条 reject_reason 均为 PRICE_TOO_LOW' ($reasons.Count -eq 2 -and ($reasons | Where-Object { $_.Trim() -ne 'PRICE_TOO_LOW' }).Count -eq 0) "reasons=$($reasons -join ',')"
$prevs = @(Invoke-MySqlQuery "select prev_price from bid_record where goods_id=$g1 and status=0 order by server_time, record_id" | Where-Object { $_ -match '\S' })
$prevOk = ($prevs.Count -eq 2 -and [double]$prevs[0].Trim() -eq 110 -and [double]$prevs[1].Trim() -eq 120)
Report '被拒两条 prev_price 记被拒时当前价（110 / 120）' $prevOk "prevs=$($prevs -join ',')"
Report '被拒不推进热态 price 仍=12000 分' ((Get-RedisHash $key1 'price') -eq '12000') "price=$(Get-RedisHash $key1 'price')"
Report '被拒不递增 count 仍=2' ((Get-RedisHash $key1 'count') -eq '2') "count=$(Get-RedisHash $key1 'count')"

# ---- 3 链校验仍只走 status=1（被拒行不构成链的一环）--------------------------
$rows = @(Invoke-MySqlQuery "select bid_price, prev_price from bid_record where goods_id=$g1 and status=1 order by server_time, record_id" | Where-Object { $_ -match '\S' })
$expectedPrev = 100.0; $chainOk = $true
foreach ($line in $rows) {
    $parts = $line -split "`t"
    $bid = [double]$parts[0]; $prev = [double]$parts[1]
    if ([math]::Abs($prev - $expectedPrev) -gt 0.001) { $chainOk = $false }
    $expectedPrev = $bid
}
Report 'prev_price 链校验只走 status=1（首条=起拍价，其后=上一条 bid）' ($chainOk -and $rows.Count -eq 2) "行数=$($rows.Count) 链完整=$chainOk"

# ---- 4 g2 未开拍：40905 落 STATUS_NOT_ALLOW，prev_price 为 NULL ----------------
$r = BidWithReq $AudA.Token $g2 210 $R5
Report '对未开拍 g2 出价被拒 40905' ($r.Status -eq 409 -and $r.Json.code -eq 40905) "HTTP=$($r.Status) code=$($r.Json.code)"
$rej2 = Get-Count "select count(*) from bid_record where goods_id=$g2 and status=0"
Report 'g2 被拒流水 status=0 一条' ($rej2 -eq 1) "count=$rej2"
$reason2 = (Invoke-MySqlQuery "select reject_reason from bid_record where goods_id=$g2 and status=0").Trim()
Report 'g2 被拒 reject_reason=STATUS_NOT_ALLOW' ($reason2 -eq 'STATUS_NOT_ALLOW') "reason=$reason2"
$nullPrev = Get-Count "select count(*) from bid_record where goods_id=$g2 and status=0 and prev_price is null"
Report 'g2 被拒 prev_price 为 NULL（无当前价，不记 0 元）' ($nullPrev -eq 1) "nullCount=$nullPrev"

# ---- 5 g3 已过期：40906 落 ENDED，prev_price=起拍价 ---------------------------
# 新规则不再有 durationSeconds：白盒把热态 endMillis 改到过去造"已过期"，紧接着出价。
# 无论落锤扫描是否已先冻结 g3，迟到出价都统一归因 ENDED + 当前价（decideReject 会回查 DB）。
$g3Past = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() - 1000
& docker exec $redisC redis-cli HSET "bid:goods:$g3" endMillis $g3Past 2>$null | Out-Null
$r = BidWithReq $AudA.Token $g3 55 $R6
Report '对已过期 g3 出价被拒 40906' ($r.Status -eq 409 -and $r.Json.code -eq 40906) "HTTP=$($r.Status) code=$($r.Json.code)"
$reason3 = (Invoke-MySqlQuery "select reject_reason from bid_record where goods_id=$g3 and status=0").Trim()
Report 'g3 被拒 reject_reason=ENDED' ($reason3 -eq 'ENDED') "reason=$reason3"
$prev3 = (Invoke-MySqlQuery "select prev_price from bid_record where goods_id=$g3 and status=0").Trim()
Report 'g3 被拒 prev_price=被拒时当前价（起拍价 50）' ([double]$prev3 -eq 50) "prev=$prev3"

# ---- 6 403 越权不落库 --------------------------------------------------------
$r = BidWithReq $Anchor.Token $g1 200 $R7
Report '主播出价被拒 403' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = BidWithReq $Op.Token $g1 200 $R8
Report '运营出价被拒 403' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "code=$($r.Json.code)"
$forbidden = Get-Count "select count(*) from bid_record where user_id in ($($Anchor.UserId), $($Op.UserId))"
Report '403 越权出价不落库（主播/运营无任何流水）' ($forbidden -eq 0) "count=$forbidden"

# ---- 7 404 不存在不落库 ------------------------------------------------------
$r = BidWithReq $AudA.Token 99999999 210 $R9
Report '对不存在拍品出价 404' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"
$notFound = Get-Count "select count(*) from bid_record where goods_id=99999999"
Report '404 不落库（无该拍品流水）' ($notFound -eq 0) "count=$notFound"

# ---- 8 40908 重复不落库（SETNX 拦在 FCALL 前）--------------------------------
$before = Get-Count "select count(*) from bid_record where request_id='$R1'"
$r = BidWithReq $AudA.Token $g1 110 $R1
Report '重复提交 R1 被秒拒 40908' ($r.Status -eq 409 -and $r.Json.code -eq 40908) "HTTP=$($r.Status) code=$($r.Json.code)"
$after = Get-Count "select count(*) from bid_record where request_id='$R1'"
Report '40908 重复不新增流水' ($after -eq $before -and $after -eq 1) "before=$before after=$after"

# ---- 9 被拒路径撞唯一键 → 40908（SETNX 丢键后的 DB 兜底）---------------------
# R2 首次出价 115 已被拒并落 status=0；删掉它的去重键模拟"主从切换丢 key"，
# 同 R2 再出 125：SETNX 放行 → FCALL 仍拒 → 落库撞 uk_request_id → 应判 40908。
Get-RedisRaw @('DEL', "bid:req:$R2") | Out-Null
$r = BidWithReq $AudA.Token $g1 125 $R2
Report '被拒路径撞 uk_request_id 判 40908（非照原拒绝码返回）' ($r.Status -eq 409 -and $r.Json.code -eq 40908) "HTTP=$($r.Status) code=$($r.Json.code)"
$r2cnt = Get-Count "select count(*) from bid_record where request_id='$R2'"
Report '撞唯一键后 R2 仍只有 1 条流水（重复未多写）' ($r2cnt -eq 1) "count=$r2cnt"

# ---- 清理：删业务数据与热态、去重键，保证可重复执行 --------------------------
Invoke-MySql "delete from bid_record where room_id in ($roomId, $roomId2)"
Invoke-MySql "delete from auction_goods where room_id in ($roomId, $roomId2)"
Invoke-MySql "delete from live_room where room_code in ('$roomCode', '$roomCode2')"
& docker exec $redisC redis-cli DEL $key1 "bid:goods:$g2" "bid:goods:$g3" "bid:req:$R2" 2>$null | Out-Null

# ---- 汇总 -------------------------------------------------------------------
Write-Output ''
Write-Output "========== 被拒落库冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
