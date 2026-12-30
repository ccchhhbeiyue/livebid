# ============================================================================
# 阶段1-7/d 冒烟：订单状态机（支付、买家取消、超时关单扫描）
#
# 验的是写侧三条流转 + 守卫：
#   1. 支付 0->1：买家本人付成功（status/paidTime 落库）、重复支付幂等、
#      非买家（观众B/卖家/运营）一律 404、匿名 401、不存在的单 404；
#   2. 取消 0->4：买家取消成功（close_reason=买家取消）、重复取消幂等、
#      已支付的单取消回 409、他人取消回 404；
#   3. 超时关单 0->5：SQL 把 pay_expire_time 改到过去，等扫描器（5 秒间隔）
#      自动关闭；已关闭的单支付/取消都回 409；
#   4. 关单后状态不可逆：已取消的单不能支付，已支付的单不能取消。
#   5. 日志观察：支付成功/买家取消/超时关闭的 INFO 各出现，且被压制的
#      selectExpired SQL 不再以 DEBUG 刷进日志（application.yml 登记生效）。
#
# 【为什么造三单】三条流转互斥、各自需要一张"干净"的待支付订单；
# 后段流转（发货/完成）不在本切片，不验。
# ============================================================================

$ErrorActionPreference = 'Stop'
# 阶段5-4：Redis 容器名兼容两种形态——本地开发 my-redis / compose livebid-redis
$redisC = if ($env:LIVEBID_REDIS_CONTAINER) { $env:LIVEBID_REDIS_CONTAINER } elseif (& docker ps --filter 'name=^/livebid-redis$' --filter 'status=running' -q 2>$null) { 'livebid-redis' } else { 'my-redis' }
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
    return ,@($out)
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
function New-Goods([string]$title, [double]$startYuan, [double]$stepYuan) {
    $g = (Invoke-Case POST "$root/goods" @{
            roomId = $script:roomId; goodsName = $title; startPrice = $startYuan
            stepPrice = $stepYuan
        } $Anchor.Token).Json.data
    if (-not $g) { throw "挂拍品失败：$title" }
    $s = Invoke-Case POST "$root/goods/$g/start" $null $Anchor.Token
    if ($s.Status -ne 200) { throw "开拍失败：$title HTTP=$($s.Status) code=$($s.Json.code) msg=$($s.Json.msg)" }
    $script:goodsIds += $g
    return [pscustomobject]@{ GoodsId = $g; Key = "bid:goods:$g" }
}

# ---- 准备：主播 + 买家A + 无关观众B + 运营，一个房间开播 ----------------------
$Anchor = New-Account 'smoke_ordst_anchor' 1
$AudA   = New-Account 'smoke_ordst_auda'   0
$AudB   = New-Account 'smoke_ordst_audb'   0
$Op     = New-Account 'smoke_ordst_op'     2
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '订单状态机冒烟间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = [long]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId)
$rs = Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token
if ($rs.Status -ne 200) { throw "开播失败 HTTP=$($rs.Status)" }

Write-Output "准备  roomId=$roomId 主播=$($Anchor.UserId) 买家A=$($AudA.UserId) 无关B=$($AudB.UserId) 运营=$($Op.UserId)"

try {
    # ========================================================================
    # 场景 0：造三张订单（A 买主播的三件拍品，各自落锤成交）
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景0 造三张订单 ----------'
    $orders = @()
    $i = 1
    foreach ($price in @(110, 220, 330)) {
        $p = New-Goods "状态机拍品$i" ($price - 10) 10
        $r = Bid $AudA.Token $p.GoodsId $price
        Report "拍品$i：A 出价 $price 成功" ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
        # 新规则出价后 10s 才自然落锤；白盒把 endMillis 收到 0.8s 后，下一轮 1s 扫描即成交。
        $pSoon = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() + 800
        Invoke-Redis @('HSET', $p.Key, 'endMillis', "$pSoon") | Out-Null
        Start-Sleep -Seconds 5
        $st = (Get-DbRow "select status from auction_goods where goods_id = $($p.GoodsId)")[0]
        Report "拍品$i 已落锤成交（status=3）" ($st -eq '3') "status=$st"
        $orders += [long]((Get-DbRow "select order_id from auction_order where goods_id = $($p.GoodsId)")[0])
        $i++
    }
    $orderPay = $orders[0]   # 用于支付场景
    $orderCancel = $orders[1] # 用于取消场景
    $orderExpire = $orders[2] # 用于超时关单场景
    Report '三单均已建出（orderId 均非零）' (($orders | Where-Object { $_ -gt 0 }).Count -eq 3) "orders=$($orders -join ',')"
    $oc = (Get-DbRow "select count(*) from auction_order where room_id = $roomId and status = 0")[0]
    Report '三单初始状态均为 0（待支付）' ($oc -eq '3') "待支付数=$oc"

    # ========================================================================
    # 场景 1：支付 0->1
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景1 支付 ----------'
    $r = Invoke-Case POST "$root/orders/$orderPay/pay" $null $AudA.Token
    Report '买家 A 支付 HTTP=200 code=20000' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
    $o = $r.Json.data
    Report '返回体 status=1（已支付）' ($o.status -eq 1) "status=$($o.status)"
    Report '返回体带 paidTime' ($null -ne $o.paidTime) "paidTime=$($o.paidTime)"
    $db = Get-DbRow "select status, paid_time is not null from auction_order where order_id = $orderPay"
    Report 'DB status=1 且 paid_time 非空' ($db[0] -eq '1' -and $db[1] -eq '1') "status=$($db[0]) paid_time有值=$($db[1])"

    $r = Invoke-Case POST "$root/orders/$orderPay/pay" $null $AudA.Token
    Report '重复支付 → 200 幂等 status=1' ($r.Status -eq 200 -and $r.Json.data.status -eq 1) "HTTP=$($r.Status) status=$($r.Json.data.status)"

    $r = Invoke-Case POST "$root/orders/$orderPay/pay" $null $AudB.Token
    Report '无关观众 B 支付 → 404 code=40401' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"
    $r = Invoke-Case POST "$root/orders/$orderPay/pay" $null $Anchor.Token
    Report '卖家支付 → 404（非买家）' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status)"
    $r = Invoke-Case POST "$root/orders/$orderPay/pay" $null $Op.Token
    Report '运营支付 → 404（运营不代付）' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status)"
    $r = Invoke-Case POST "$root/orders/123456789012345/pay" $null $AudA.Token
    Report '不存在的订单支付 → 404 code=40401' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status)"
    $r = Invoke-Case POST "$root/orders/$orderPay/pay" $null $null
    Report '匿名支付 → 401 code=40102' ($r.Status -eq 401 -and $r.Json.code -eq 40102) "HTTP=$($r.Status) code=$($r.Json.code)"

    $r = Invoke-Case POST "$root/orders/$orderPay/cancel" $null $AudA.Token
    Report '已支付的单取消 → 409 code=40901（钱已付不可退）' ($r.Status -eq 409 -and $r.Json.code -eq 40901) "HTTP=$($r.Status) code=$($r.Json.code)"

    # ========================================================================
    # 场景 2：买家取消 0->4
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景2 买家取消 ----------'
    $r = Invoke-Case POST "$root/orders/$orderCancel/cancel" $null $AudA.Token
    Report '买家 A 取消 HTTP=200 code=20000' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
    $o = $r.Json.data
    Report '返回体 status=4（买家取消）' ($o.status -eq 4) "status=$($o.status)"
    Report '返回体 closeReason=买家取消' ($o.closeReason -eq '买家取消') "closeReason=$($o.closeReason)"
    $db = Get-DbRow "select status, close_reason from auction_order where order_id = $orderCancel"
    Report 'DB status=4 close_reason=买家取消' ($db[0] -eq '4' -and $db[1] -eq '买家取消') "status=$($db[0]) reason=$($db[1])"

    $r = Invoke-Case POST "$root/orders/$orderCancel/cancel" $null $AudA.Token
    Report '重复取消 → 200 幂等 status=4' ($r.Status -eq 200 -and $r.Json.data.status -eq 4) "HTTP=$($r.Status) status=$($r.Json.data.status)"

    $r = Invoke-Case POST "$root/orders/$orderCancel/cancel" $null $AudB.Token
    Report '无关观众 B 取消 A 的单 → 404' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status)"
    $r = Invoke-Case POST "$root/orders/$orderCancel/cancel" $null $Anchor.Token
    Report '卖家取消买家的单 → 404（非买家）' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status)"

    $r = Invoke-Case POST "$root/orders/$orderCancel/pay" $null $AudA.Token
    Report '已取消的单支付 → 409 code=40901（状态不可逆）' ($r.Status -eq 409 -and $r.Json.code -eq 40901) "HTTP=$($r.Status) code=$($r.Json.code)"

    # ========================================================================
    # 场景 3：超时关单 0->5（扫描器 5 秒一轮）
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景3 超时关单 ----------'
    Invoke-MySql "update auction_order set pay_expire_time = date_sub(now(3), interval 1 minute) where order_id = $orderExpire"
    $expireSet = (Get-DbRow "select pay_expire_time < now(3) from auction_order where order_id = $orderExpire")[0]
    Report '已把订单3 的 pay_expire_time 改到过去' ($expireSet -eq '1') "已过期=$expireSet"

    $closed = $false
    for ($w = 0; $w -lt 15; $w++) {
        Start-Sleep -Seconds 1
        $st = (Get-DbRow "select status from auction_order where order_id = $orderExpire")[0]
        if ($st -eq '5') { $closed = $true; break }
    }
    Report '扫描器在 15 秒内自动关单（status=5）' $closed "等待秒数≈$($w + 1)"
    $db = Get-DbRow "select status, close_reason from auction_order where order_id = $orderExpire"
    Report 'DB status=5 close_reason=支付超时' ($db[0] -eq '5' -and $db[1] -eq '支付超时') "status=$($db[0]) reason=$($db[1])"

    $r = Invoke-Case POST "$root/orders/$orderExpire/pay" $null $AudA.Token
    Report '已超时关闭的单支付 → 409 code=40901' ($r.Status -eq 409 -and $r.Json.code -eq 40901) "HTTP=$($r.Status) code=$($r.Json.code)"
    $r = Invoke-Case POST "$root/orders/$orderExpire/cancel" $null $AudA.Token
    Report '已超时关闭的单取消 → 409 code=40901' ($r.Status -eq 409 -and $r.Json.code -eq 40901) "HTTP=$($r.Status) code=$($r.Json.code)"

    # ========================================================================
    # 场景 4：日志观察（INFO 痕迹 + selectExpired 压制生效）
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景4 日志观察 ----------'
    $tail = Get-Content -Path (Join-Path $repoRoot 'logs\livebid.log') -Tail 4000 -Encoding UTF8
    Report '日志有「订单支付成功」INFO' (@($tail | Select-String -Pattern '订单支付成功 orderId=').Count -ge 1) "命中=$(@($tail | Select-String -Pattern '订单支付成功 orderId=').Count)"
    Report '日志有「订单买家取消」INFO' (@($tail | Select-String -Pattern '订单买家取消 orderId=').Count -ge 1) "命中=$(@($tail | Select-String -Pattern '订单买家取消 orderId=').Count)"
    Report '日志有「订单超时关闭」INFO' (@($tail | Select-String -Pattern '订单超时关闭 orderId=').Count -ge 1) "命中=$(@($tail | Select-String -Pattern '订单超时关闭 orderId=').Count)"
    Report '越权支付/取消留下审计 WARN' (@($tail | Select-String -Pattern '越权操作订单被拒').Count -ge 1) "命中=$(@($tail | Select-String -Pattern '越权操作订单被拒').Count)"
    $quiet = @($tail | Select-String -Pattern 'selectExpired')
    Report 'selectExpired SQL 被压制（日志 0 命中）' ($quiet.Count -eq 0) "命中=$($quiet.Count)"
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
Write-Output "========== 订单状态机 1-7/d 冒烟：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
