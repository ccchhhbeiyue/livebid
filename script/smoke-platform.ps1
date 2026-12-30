# ============================================================================
# 阶段3-3 冒烟测试：模拟平台适配器（状态驱动 / 入站回调 / 直播竞拍联动）
#
# 验的链路：
#   1 诊断端点需登录（匿名 401），开播前模拟平台 liveState=OFFLINE、无绑定商品；
#   2 出站联动-开播：POST /rooms/{roomCode}/start 后诊断 liveState=LIVE；
#   3 出站联动-开拍：POST /goods/{id}/start 后 boundGoodsIds 含该 goodsId；
#   4 入站回调负向：缺签名头 / 时间戳超窗 / 验签失败 → 401/40101，
#     载荷非法（签名合法）→ 400/40000；
#   5 入站回调正向：合法 ENTER → 200/20000 且房间 total_view_count +1；
#     同一 nonce 原样重放 → 409/40902 且不重复计数；
#     同 eventId 换新 nonce 重投 → 200/20000 幂等成功且不重复计数；
#   6 出站联动-落锤：出价后白盒到期落锤，诊断回传结果 sold/买受人/成交价/次数/ref，
#     reportedAtMillis>0，且商品已从 boundGoodsIds 解绑；
#   7 出站联动-下播：POST /rooms/{roomCode}/stop 后诊断 liveState=OFFLINE。
#
# 回调签名：hex(HMAC-SHA256(callback-secret, timestamp + "\n" + nonce + "\n" + rawBody))
# PS5.1 没有 [Convert]::ToHexString，用逐字节 ToString('x2') 拼接。
# ============================================================================

$ErrorActionPreference = 'Stop'
# 阶段5-4：Redis 容器名兼容两种形态——本地开发 my-redis / compose livebid-redis
$redisC = if ($env:LIVEBID_REDIS_CONTAINER) { $env:LIVEBID_REDIS_CONTAINER } elseif (& docker ps --filter 'name=^/livebid-redis$' --filter 'status=running' -q 2>$null) { 'livebid-redis' } else { 'my-redis' }
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$root = 'http://localhost:8080'
$callbackSecret = 'simulated-callback-secret'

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

function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'"
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}

function Get-CallbackSignature([string]$secret, [string]$timestamp, [string]$nonce, [string]$rawBody) {
    # 不能用 [HMACSHA256]::Create()：PS5.1 会解析到基类 HMAC.Create()，默认返回 HMACSHA1
    $hmac = New-Object System.Security.Cryptography.HMACSHA256
    try {
        $hmac.Key = [System.Text.Encoding]::UTF8.GetBytes($secret)
        $canonical = $timestamp + "`n" + $nonce + "`n" + $rawBody
        $digest = $hmac.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($canonical))
    } finally {
        $hmac.Dispose()
    }
    return (-join ($digest | ForEach-Object { $_.ToString('x2') }))
}

function Invoke-CallbackRaw([string]$timestamp, [string]$nonce, [string]$signature, [string]$rawBody) {
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, "$root/platform/callbacks/simulated")
    $req.Content = New-Object System.Net.Http.StringContent($rawBody, [System.Text.Encoding]::UTF8, 'application/json')
    if (-not [string]::IsNullOrEmpty($timestamp)) { [void]$req.Headers.TryAddWithoutValidation('X-Platform-Timestamp', $timestamp) }
    if (-not [string]::IsNullOrEmpty($nonce)) { [void]$req.Headers.TryAddWithoutValidation('X-Platform-Nonce', $nonce) }
    if (-not [string]::IsNullOrEmpty($signature)) { [void]$req.Headers.TryAddWithoutValidation('X-Platform-Signature', $signature) }
    $resp = $client.SendAsync($req).GetAwaiter().GetResult()
    $bytes = $resp.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()
    $json2 = if ($bytes.Length -gt 0) { [System.Text.Encoding]::UTF8.GetString($bytes) | ConvertFrom-Json } else { $null }
    return [pscustomobject]@{ Status = [int]$resp.StatusCode; Json = $json2 }
}

function Send-SignedCallback([string]$timestamp, [string]$nonce, [string]$rawBody, [string]$secret) {
    $sig = Get-CallbackSignature $secret $timestamp $nonce $rawBody
    return Invoke-CallbackRaw $timestamp $nonce $sig $rawBody
}

function New-CallbackBody($fields) {
    return ($fields | ConvertTo-Json -Compress)
}

function Get-RoomDiag([string]$token, [string]$code) {
    return Invoke-Case GET "$root/platform/simulated/rooms/$code" $null $token
}
function Wait-RoomDiag([string]$token, [string]$code, [scriptblock]$predicate, [int]$timeoutMs) {
    $deadline = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() + $timeoutMs
    while ($true) {
        $r = Get-RoomDiag $token $code
        if ($r.Status -eq 200 -and $null -ne $r.Json -and $null -ne $r.Json.data) {
            $hit = $false
            try { $hit = [bool](& $predicate $r.Json.data) } catch { $hit = $false }
            if ($hit) { return $r }
        }
        if ([DateTimeOffset]::Now.ToUnixTimeMilliseconds() -ge $deadline) { return $r }
        Start-Sleep -Milliseconds 150
    }
}
function Wait-GoodsStatus([long]$goodsId, [string]$want, [int]$timeoutMs) {
    $deadline = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() + $timeoutMs
    while ([DateTimeOffset]::Now.ToUnixTimeMilliseconds() -lt $deadline) {
        $st = Invoke-MySqlScalar "select status from auction_goods where goods_id=$goodsId"
        if ($st -eq $want) { return $true }
        Start-Sleep -Milliseconds 200
    }
    return $false
}

# ---- 准备：商家 + 观众，建房 + 挂拍品 ---------------------------------------
$Anchor = New-Account 'smoke_plat_anchor' 1
$Aud    = New-Account 'smoke_plat_aud'    0
Write-Output "准备  商家=$($Anchor.UserId) 观众=$($Aud.UserId)"

$roomCode = (Invoke-Case POST "$root/rooms" @{ roomTitle = '平台联动冒烟间' } $Anchor.Token).Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = [long]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId)
$goodsId = [long]((Invoke-Case POST "$root/goods" @{
        roomId = $roomId; goodsName = '平台联动拍品'; startPrice = 100.00; stepPrice = 10.00
    } $Anchor.Token).Json.data)
if ($goodsId -le 0) { throw '挂拍品失败，无法继续' }
Write-Output "准备  roomCode=$roomCode roomId=$roomId goodsId=$goodsId"

# ============================================================================
# 1 诊断端点鉴权与初始状态
# ============================================================================
Write-Output ''
Write-Output '---------- 1 诊断端点鉴权与初始状态 ----------'
$anon = Get-RoomDiag '' $roomCode
Report '诊断端点匿名访问被拒 401' ($anon.Status -eq 401) "HTTP=$($anon.Status)"
$diag0 = Get-RoomDiag $Anchor.Token $roomCode
Report '诊断端点可读且 provider=SIMULATED' ($diag0.Status -eq 200 -and $diag0.Json.data.provider -eq 'SIMULATED') "provider=$($diag0.Json.data.provider)"
Report '开播前模拟平台 liveState=OFFLINE' ($diag0.Json.data.liveState -eq 'OFFLINE') "liveState=$($diag0.Json.data.liveState)"
Report '开播前无绑定商品' (-not (@($diag0.Json.data.boundGoodsIds) -contains $goodsId)) "bound=$(@($diag0.Json.data.boundGoodsIds) -join ',')"

# ============================================================================
# 2 出站联动：开播 → LIVE
# ============================================================================
Write-Output ''
Write-Output '---------- 2 出站联动：开播 → LIVE ----------'
$r = Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token
Report '主播开播成功' ($r.Status -eq 200) "HTTP=$($r.Status)"
$diagLive = Wait-RoomDiag $Anchor.Token $roomCode { param($d) $d.liveState -eq 'LIVE' } 3000
Report '开播后模拟平台 liveState=LIVE（出站联动）' ($diagLive.Status -eq 200 -and $diagLive.Json.data.liveState -eq 'LIVE') "liveState=$($diagLive.Json.data.liveState)"

# ============================================================================
# 3 出站联动：开拍 → 绑定商品
# ============================================================================
Write-Output ''
Write-Output '---------- 3 出站联动：开拍 → 绑定商品 ----------'
$r = Invoke-Case POST "$root/goods/$goodsId/start" $null $Anchor.Token
Report '主播开拍成功' ($r.Status -eq 200) "HTTP=$($r.Status)"
$diagBind = Wait-RoomDiag $Anchor.Token $roomCode { param($d) @($d.boundGoodsIds) -contains $goodsId } 3000
Report '开拍后模拟平台已绑定该商品（出站联动）' ($diagBind.Status -eq 200 -and (@($diagBind.Json.data.boundGoodsIds) -contains $goodsId)) "bound=$(@($diagBind.Json.data.boundGoodsIds) -join ',')"

# ============================================================================
# 4 入站回调：负向校验（401/40101、400/40000）
# ============================================================================
Write-Output ''
Write-Output '---------- 4 入站回调：负向校验 ----------'
$g = [guid]::NewGuid().ToString('N')
$now = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$probeBody = New-CallbackBody @{
    eventId = "evt-probe-$g"; type = 'ENTER'; roomCode = $roomCode; viewerId = [string]$Aud.UserId
    viewerNickname = 'viewer'; content = ''; occurredAtMillis = $now
}

$r = Invoke-CallbackRaw ([string]$now) "nonce-nosig-$g" '' $probeBody
Report '缺签名头 → 401/40101' ($r.Status -eq 401 -and $r.Json.code -eq 40101) "HTTP=$($r.Status) code=$($r.Json.code)"

$oldTs = [string]($now - 6 * 60 * 1000)
$r = Send-SignedCallback $oldTs "nonce-old-$g" $probeBody $callbackSecret
Report '时间戳超窗（-6min）→ 401/40101' ($r.Status -eq 401 -and $r.Json.code -eq 40101) "HTTP=$($r.Status) code=$($r.Json.code)"

$r = Send-SignedCallback ([string]$now) "nonce-badsig-$g" $probeBody 'wrong-secret'
Report '错误密钥签名 → 401/40101' ($r.Status -eq 401 -and $r.Json.code -eq 40101) "HTTP=$($r.Status) code=$($r.Json.code)"

$badTypeBody = New-CallbackBody @{
    eventId = "evt-badtype-$g"; type = 'DANCE'; roomCode = $roomCode; viewerId = [string]$Aud.UserId
    viewerNickname = 'viewer'; content = ''; occurredAtMillis = $now
}
$r = Send-SignedCallback ([string]$now) "nonce-badtype-$g" $badTypeBody $callbackSecret
Report '非法事件类型（签名合法）→ 400/40000' ($r.Status -eq 400 -and $r.Json.code -eq 40000) "HTTP=$($r.Status) code=$($r.Json.code)"

# ============================================================================
# 5 入站回调：合法 ENTER 分发 / 防重放 / 幂等
# ============================================================================
Write-Output ''
Write-Output '---------- 5 入站回调：合法 ENTER 分发 / 防重放 / 幂等 ----------'
$viewBefore = [int]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.totalViewCount)
$okNonce = "nonce-ok-$g"
$okEvent = "evt-ok-$g"
$okTs = [string]([DateTimeOffset]::Now.ToUnixTimeMilliseconds())
$okBody = New-CallbackBody @{
    eventId = $okEvent; type = 'ENTER'; roomCode = $roomCode; viewerId = [string]$Aud.UserId
    viewerNickname = 'viewer'; content = ''
    occurredAtMillis = ([DateTimeOffset]::Now.ToUnixTimeMilliseconds() + 2000)
}
$r = Send-SignedCallback $okTs $okNonce $okBody $callbackSecret
Report '合法 ENTER 回调成功 200/20000（无需用户令牌）' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
$viewAfter = [int]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.totalViewCount)
Report '入站事件分发到 room：total_view_count +1' ($viewAfter -eq ($viewBefore + 1)) "before=$viewBefore after=$viewAfter"

$r = Send-SignedCallback $okTs $okNonce $okBody $callbackSecret
Report '同一 nonce 原样重放 → 409/40902' ($r.Status -eq 409 -and $r.Json.code -eq 40902) "HTTP=$($r.Status) code=$($r.Json.code)"
$viewReplay = [int]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.totalViewCount)
Report '重放请求不触发二次分发' ($viewReplay -eq $viewAfter) "afterReplay=$viewReplay"

$dupNonce = "nonce-dup-$g"
$dupTs = [string]([DateTimeOffset]::Now.ToUnixTimeMilliseconds())
$r = Send-SignedCallback $dupTs $dupNonce $okBody $callbackSecret
Report '同 eventId 换新 nonce 重投 → 200/20000 幂等成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
$viewDup = [int]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.totalViewCount)
Report '幂等重投不重复计数' ($viewDup -eq $viewAfter) "afterDup=$viewDup"

# ============================================================================
# 6 出站联动：落锤 → 回传竞拍结果 + 解绑
# ============================================================================
Write-Output ''
Write-Output '---------- 6 出站联动：落锤 → 回传竞拍结果 + 解绑 ----------'
$bid = Invoke-Case POST "$root/goods/$goodsId/bid" @{
    bidPrice = 110; requestId = [guid]::NewGuid().ToString()
    clientTime = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
} $Aud.Token
Report '观众出价 110 成功' ($bid.Status -eq 200) "HTTP=$($bid.Status) current=$($bid.Json.data.currentPrice)"

$endSet = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() + 1000
& docker exec $redisC redis-cli HSET "bid:goods:$goodsId" endMillis $endSet 2>$null | Out-Null
$settled = Wait-GoodsStatus $goodsId '3' 6000
Report '白盒到期：落锤成交 status=3' $settled "settled=$settled"

$reported = $null; $reportedAt = 0; $boundAfter = @()
$deadline = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() + 4000
while ([DateTimeOffset]::Now.ToUnixTimeMilliseconds() -lt $deadline) {
    $gRes = Invoke-Case GET "$root/platform/simulated/goods/$goodsId/result" $null $Anchor.Token
    $dRes = Get-RoomDiag $Anchor.Token $roomCode
    if ($gRes.Status -eq 200 -and $dRes.Status -eq 200 -and $null -ne $gRes.Json.data.reported) {
        $reported = $gRes.Json.data.reported
        $reportedAt = [long]$gRes.Json.data.reportedAtMillis
        $boundAfter = @($dRes.Json.data.boundGoodsIds)
        if (-not ($boundAfter -contains $goodsId)) { break }
    }
    Start-Sleep -Milliseconds 150
}

Report '落锤后模拟平台收到结果回传' ($null -ne $reported) "reported=$($null -ne $reported)"
if ($null -ne $reported) {
    Report '回传 sold=true' ($reported.sold -eq $true) "sold=$($reported.sold)"
    Report '回传 winnerUserId=观众' ([long]$reported.winnerUserId -eq [long]$Aud.UserId) "winner=$($reported.winnerUserId) 期望=$($Aud.UserId)"
    Report '回传 finalPrice=110' ([double]$reported.finalPrice -eq 110) "price=$($reported.finalPrice)"
    Report '回传 bidCount=1' ($reported.bidCount -eq 1) "bidCount=$($reported.bidCount)"
    Report '回传商品引用为绑定 ref' ($reported.product.externalProductId -eq "sim-product-$roomCode-$goodsId") "product=$($reported.product.externalProductId)"
    Report '回传 settledAtMillis > 0' ([long]$reported.settledAtMillis -gt 0) "settledAt=$($reported.settledAtMillis)"
}
Report '回传接收时刻 reportedAtMillis > 0' ($reportedAt -gt 0) "reportedAtMillis=$reportedAt"
Report '落锤回传后商品已解绑（boundGoodsIds 不含 goodsId）' (-not ($boundAfter -contains $goodsId)) "bound=$($boundAfter -join ',')"

# ============================================================================
# 7 出站联动：下播 → OFFLINE
# ============================================================================
Write-Output ''
Write-Output '---------- 7 出站联动：下播 → OFFLINE ----------'
$r = Invoke-Case POST "$root/rooms/$roomCode/stop" $null $Anchor.Token
Report '主播下播成功' ($r.Status -eq 200) "HTTP=$($r.Status)"
$diagOff = Wait-RoomDiag $Anchor.Token $roomCode { param($d) $d.liveState -eq 'OFFLINE' } 3000
Report '下播后模拟平台 liveState=OFFLINE（出站联动）' ($diagOff.Status -eq 200 -and $diagOff.Json.data.liveState -eq 'OFFLINE') "liveState=$($diagOff.Json.data.liveState)"

# ---- 清理 -------------------------------------------------------------------
Invoke-MySql "delete from auction_order where goods_id=$goodsId"
Invoke-MySql "delete from bid_record where room_id=$roomId"
Invoke-MySql "delete from auction_goods where room_id=$roomId"
Invoke-MySql "delete from live_room where room_code='$roomCode'"
& docker exec $redisC redis-cli DEL "bid:goods:$goodsId" 2>$null | Out-Null
& docker exec $redisC redis-cli DEL "bid:rank:$goodsId" 2>$null | Out-Null
foreach ($k in @("livebid:platform:callback:nonce:$okNonce", "livebid:platform:callback:nonce:$dupNonce",
        "livebid:platform:callback:event:$okEvent")) {
    & docker exec $redisC redis-cli DEL $k 2>$null | Out-Null
}

Write-Output ''
Write-Output "========== 模拟平台冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
