# ============================================================================
# 阶段1-7/c 冒烟：订单查询接口（买家/卖家视角、状态筛选、分页、详情权限）
#
# 验的是读侧：
#   1. 买家视角：A 的两张订单按 order_id 降序返回，total 正确；
#   2. 状态筛选：?status=0 命中全部（都待支付），?status=1 命中 0；
#   3. 分页：pageSize=1 → pages=2，第 2 页拿到另一条；
#   4. 卖家视角：主播 ?role=seller 看到两单；他作为买家（默认视角）看到 0 单；
#   5. 详情权限：买家 A / 卖家主播 / 运营可读；无关观众 B 与不存在的订单都回 404（code 40401）；
#   6. 匿名 401；role 传错 400；?userId= 注入无效（查的仍是令牌本人的订单）。
#
# 【为什么造两单就够】列表/筛选/分页需要 >=2 条数据；详情权限需要
# "买家本人 / 卖家本人 / 运营 / 无关用户"四种身份，两个拍品刚好凑齐。
# 流拍不建单已由 1-7/b 的落锤冒烟覆盖，这里不重复。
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
$Anchor = New-Account 'smoke_ordq_anchor' 1
$AudA   = New-Account 'smoke_ordq_auda'   0
$AudB   = New-Account 'smoke_ordq_audb'   0
$Op     = New-Account 'smoke_ordq_op'     2
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '订单查询冒烟间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = [long]((Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId)
$rs = Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token
if ($rs.Status -ne 200) { throw "开播失败 HTTP=$($rs.Status)" }

Write-Output "准备  roomId=$roomId 主播=$($Anchor.UserId) 买家A=$($AudA.UserId) 无关B=$($AudB.UserId) 运营=$($Op.UserId)"

try {
    # ========================================================================
    # 场景 0：造两张订单（A 买主播的两件拍品，各自落锤成交）
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景0 造两张订单 ----------'
    $p1 = New-Goods '订单查询拍品1' 100.00 10.00
    $r = Bid $AudA.Token $p1.GoodsId 110
    Report '拍品1：A 出价 110 成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
    # 新规则出价后 10s 才自然落锤；白盒把 endMillis 收到 0.8s 后，下一轮 1s 扫描即成交。
    $p1Soon = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() + 800
    Invoke-Redis @('HSET', $p1.Key, 'endMillis', "$p1Soon") | Out-Null
    Start-Sleep -Seconds 5
    $st = (Get-DbRow "select status from auction_goods where goods_id = $($p1.GoodsId)")[0]
    Report '拍品1 已落锤成交（status=3）' ($st -eq '3') "status=$st"

    $p2 = New-Goods '订单查询拍品2' 200.00 20.00
    $r = Bid $AudA.Token $p2.GoodsId 220
    Report '拍品2：A 出价 220 成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
    $p2Soon = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() + 800
    Invoke-Redis @('HSET', $p2.Key, 'endMillis', "$p2Soon") | Out-Null
    Start-Sleep -Seconds 5
    $st = (Get-DbRow "select status from auction_goods where goods_id = $($p2.GoodsId)")[0]
    Report '拍品2 已落锤成交（status=3）' ($st -eq '3') "status=$st"

    $oc = (Get-DbRow "select count(*) from auction_order where room_id = $roomId")[0]
    Report '两件拍品各建一单（共 2 单）' ($oc -eq '2') "订单数=$oc"

    # ========================================================================
    # 场景 1：买家视角列表（默认 role=buyer）
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景1 买家视角列表 ----------'
    $r = Invoke-Case GET "$root/orders" $null $AudA.Token
    Report 'A 请求我的订单 HTTP=200' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
    $data = $r.Json.data
    Report 'total=2' ($data.total -eq 2) "total=$($data.total)"
    Report 'list 共 2 条' (@($data.list).Count -eq 2) "条数=$(@($data.list).Count)"
    $list = @($data.list)
    $orderNew = [long]$list[0].orderId
    $orderOld = [long]$list[1].orderId
    Report '按 order_id 降序（新单在前）' ($orderNew -gt $orderOld) "list[0]=$orderNew list[1]=$orderOld"
    Report '两条订单都属于 A（buyerId 全等于 A）' ((@($list | Where-Object { $_.buyerId -eq $AudA.UserId })).Count -eq 2) "buyerId=$($list[0].buyerId),$($list[1].buyerId)"
    Report '订单携带商品名快照' ($list[0].goodsName -eq '订单查询拍品2' -and $list[1].goodsName -eq '订单查询拍品1') "goodsName=$($list[0].goodsName) / $($list[1].goodsName)"
    Report '订单初始状态均为 0（待支付）' ($list[0].status -eq 0 -and $list[1].status -eq 0) "status=$($list[0].status),$($list[1].status)"

    # ========================================================================
    # 场景 2：状态筛选
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景2 状态筛选 ----------'
    $r = Invoke-Case GET "$root/orders?status=0" $null $AudA.Token
    Report '?status=0 命中 2 单' ($r.Json.data.total -eq 2) "total=$($r.Json.data.total)"
    $r = Invoke-Case GET "$root/orders?status=1" $null $AudA.Token
    Report '?status=1 命中 0 单' ($r.Json.data.total -eq 0 -and @($r.Json.data.list).Count -eq 0) "total=$($r.Json.data.total)"

    # ========================================================================
    # 场景 3：分页
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景3 分页 ----------'
    $r = Invoke-Case GET "$root/orders?pageSize=1" $null $AudA.Token
    $d = $r.Json.data
    Report 'pageSize=1：total=2 pages=2 本页 1 条' ($d.total -eq 2 -and $d.pages -eq 2 -and @($d.list).Count -eq 1) "total=$($d.total) pages=$($d.pages) 条数=$(@($d.list).Count)"
    Report '第 1 页是新单' ([long]$d.list[0].orderId -eq $orderNew) "orderId=$($d.list[0].orderId) 期望=$orderNew"
    $r = Invoke-Case GET "$root/orders?pageSize=1&pageNum=2" $null $AudA.Token
    $d = $r.Json.data
    Report '第 2 页是旧单' (@($d.list).Count -eq 1 -and [long]$d.list[0].orderId -eq $orderOld) "orderId=$($d.list[0].orderId) 期望=$orderOld"

    # ========================================================================
    # 场景 4：卖家视角
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景4 卖家视角 ----------'
    $r = Invoke-Case GET "$root/orders?role=seller" $null $Anchor.Token
    Report '主播 ?role=seller 看到 2 单' ($r.Json.data.total -eq 2) "total=$($r.Json.data.total)"
    Report '卖家视角的订单 sellerId 全等于主播' ((@($r.Json.data.list | Where-Object { $_.sellerId -eq $Anchor.UserId })).Count -eq 2) "sellerId=$($r.Json.data.list[0].sellerId)"
    $r = Invoke-Case GET "$root/orders" $null $Anchor.Token
    Report '主播作为买家（默认视角）看到 0 单' ($r.Json.data.total -eq 0) "total=$($r.Json.data.total)"
    $r = Invoke-Case GET "$root/orders" $null $AudB.Token
    Report '无关观众 B 的订单列表为 0 单' ($r.Json.data.total -eq 0) "total=$($r.Json.data.total)"

    # ========================================================================
    # 场景 5：详情与权限
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景5 详情与权限 ----------'
    $r = Invoke-Case GET "$root/orders/$orderNew" $null $AudA.Token
    $o = $r.Json.data
    Report '买家 A 读详情 HTTP=200' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
    Report '详情 orderId 正确' ([long]$o.orderId -eq $orderNew) "orderId=$($o.orderId) 期望=$orderNew"
    Report '详情成交价快照=220.00' ([double]$o.dealPrice -eq 220) "dealPrice=$($o.dealPrice)"
    Report '详情带货品名快照' ($o.goodsName -eq '订单查询拍品2') "goodsName=$($o.goodsName)"
    Report '详情带支付截止时间' ($null -ne $o.payExpireTime) "payExpireTime=$($o.payExpireTime)"
    Report '详情带落锤时间' ($null -ne $o.settleTime) "settleTime=$($o.settleTime)"

    $r = Invoke-Case GET "$root/orders/$orderNew" $null $Anchor.Token
    Report '卖家主播读详情 HTTP=200' ($r.Status -eq 200) "HTTP=$($r.Status)"
    $r = Invoke-Case GET "$root/orders/$orderNew" $null $Op.Token
    Report '运营读详情 HTTP=200' ($r.Status -eq 200) "HTTP=$($r.Status)"

    $r = Invoke-Case GET "$root/orders/$orderNew" $null $AudB.Token
    Report '无关观众 B 读详情 → 404 code=40401（不泄露存在性）' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"

    $r = Invoke-Case GET "$root/orders/123456789012345" $null $AudA.Token
    Report '不存在的订单 → 404 code=40401' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"

    $tail = Get-Content -Path (Join-Path $repoRoot 'logs\livebid.log') -Tail 4000 -Encoding UTF8
    $audit = @($tail | Select-String -Pattern '越权访问订单被拒')
    Report '越权访问留下审计 WARN 痕迹' ($audit.Count -ge 1) "命中=$($audit.Count)"

    # ========================================================================
    # 场景 6：入参与鉴权边界
    # ========================================================================
    Write-Output ''
    Write-Output '---------- 场景6 入参与鉴权边界 ----------'
    $r = Invoke-Case GET "$root/orders" $null $null
    Report '匿名请求 → 401 code=40102（令牌缺失）' ($r.Status -eq 401 -and $r.Json.code -eq 40102) "HTTP=$($r.Status) code=$($r.Json.code)"

    $r = Invoke-Case GET "$root/orders?role=hacker" $null $AudA.Token
    Report 'role 非法 → 400' ($r.Status -eq 400) "HTTP=$($r.Status) code=$($r.Json.code)"

    $r = Invoke-Case GET "$root/orders?userId=$($AudB.UserId)" $null $AudA.Token
    Report '?userId= 注入无效：仍只返回 A 的 2 单' ($r.Json.data.total -eq 2 -and (@($r.Json.data.list | Where-Object { $_.buyerId -eq $AudB.UserId })).Count -eq 0) "total=$($r.Json.data.total)"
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
Write-Output "========== 订单查询 1-7/c 冒烟：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
