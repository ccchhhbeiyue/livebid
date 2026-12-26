# ============================================================================
# 阶段 2-4 模拟器与压测：直播间多观众 + 高频出价编排脚本
#
# 两个场景各用一件独立拍品（都 100 元起拍、10 元步长）：
#   场景 1 扇出验证（fanout）：在「扇出拍品」上 FanoutViewers 条观众连接、串行 FanoutBids 手有效价，
#          验「每次有效出价都被推到每一条连接」的完整性；跑完立即对账并白盒终结该拍品；
#   场景 2 混合压测（simulate）：在「混合压测拍品」上 Viewers 条观众连接 + Bidders 个出价观众
#          按节奏连续出价 DurationSec 秒，测真实混合流量下的延迟分位、拒绝分布、吞吐与事件送达率。
#
# 【为什么拆两件拍品，而不是同一件价格接续】
#   2-1 新规则：最后一手有效出价 + 静默 5s + 确认 5s = 10s 无人加价即自然落锤。
#   同一件拍品在 fanout 结束后还要经历 drain、关连接、重启 JVM、准备账号、建立上千连接，
#   空窗极易超过 10s，拍品在 simulate 开跑前就已经落锤（实测 12-14 22:49：出价全收 40906 已结束）。
#   拆开后：扇出拍品跑完立即白盒终结（置流拍 + 删 Redis 热态/榜单）；模拟拍品临到 simulate 前
#   才挂品开拍，距 30s 首手窗口余量充足，两场景数据也各算各的、互不污染。
#
# 【千连接建连提示（12-14 实测定位）】
#   上千条 WS 连接同一瞬间发起时，模拟器偶发少量 ConnectException（<-ClosedChannelException）。
#   逐层排除：裸 TCP 1000 并发 100% 成功、服务端注册数与客户端 connected 数一致（失败根本没到服务端）、
#   纯 HTTP 并发 1000 同样复现——根因在 JDK 21 HttpClient(Windows) 突发建连时「首连失败后
#   在同一坏 channel 上重试」的缺陷，与 WS 握手和服务端无关。
#   模拟器每个连接最多 3 次建连尝试兜底（每次全新连接、带抖动退避），重试次数如实输出 connectRetries。
#
# 压测结束做三方对账（HTTP 响应 ↔ Redis 热态/榜单 ↔ MySQL 流水），
# 不变量：有效流水数 == accepted 总数、热态次数/价格 == 流水、ZSet 成员 == 有效出价人。
#
# 用法（默认档位适合本机基线；加压时按需调参数）：
#   powershell -NoProfile -ExecutionPolicy Bypass -File script\load-sim.ps1
#   powershell -NoProfile -ExecutionPolicy Bypass -File script\load-sim.ps1 -Viewers 200 -Bidders 40 -DurationSec 10 -BidIntervalMs 100
#   powershell -NoProfile -ExecutionPolicy Bypass -File script\load-sim.ps1 -SkipFanout
#
# 【为什么压测完必须清理】
#   脚本自己建主播/房间/拍品/开拍，账号名带本次随机前缀，结束时删流水、拍品、房间与模拟账号
#   （并先把拍品置为已流拍，避免秒级落锤扫描在清理间隙把它扫成订单）。
#   Redis 幂等键 bid:req:* 有 5 分钟 TTL，不主动扫删，自动过期。
# ============================================================================
param(
    [int]$Viewers = 100,
    [int]$Bidders = 20,
    [int]$DurationSec = 8,
    [int]$BidIntervalMs = 300,
    [int]$FanoutViewers = 100,
    [int]$FanoutBids = 3,
    [switch]$SkipFanout
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

# DB 凭据平时只存在用户级环境变量里；从新开的非登录 shell 执行时补一次，避免读到空串。
if (-not $env:DB_USERNAME) { $env:DB_USERNAME = [Environment]::GetEnvironmentVariable('DB_USERNAME', 'User') }
if (-not $env:DB_PASSWORD) { $env:DB_PASSWORD = [Environment]::GetEnvironmentVariable('DB_PASSWORD', 'User') }

if ($Viewers -lt 1) { throw 'Viewers 至少为 1' }
if ($Bidders -lt 1 -or $Bidders -gt $Viewers) { throw 'Bidders 需在 1 ~ Viewers 之间' }
if ($DurationSec -lt 1) { throw 'DurationSec 至少为 1' }
if ($BidIntervalMs -lt 1) { throw 'BidIntervalMs 至少为 1' }
if (-not $SkipFanout -and $FanoutViewers -lt 1) { throw 'FanoutViewers 至少为 1' }

$root = 'http://localhost:8080'
$wsRoot = 'ws://localhost:8080'
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$simPath = Join-Path $scriptDir 'RoomSimulator.java'
if (-not (Test-Path -LiteralPath $simPath)) { throw "找不到模拟器：$simPath" }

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
function Invoke-MySqlQuery([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-N', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & $mysql @q 2>$null
    $ErrorActionPreference = $prevEap
    return $out
}
function Get-MySqlScalar([string]$sql) {
    $rows = @(Invoke-MySqlQuery $sql | Where-Object { $_ -match '\S' })
    if ($rows.Count -eq 0) { return '' }
    return ([string]$rows[0]).Trim()
}

function Get-RedisHash([string]$key, [string]$field) {
    $out = & docker exec my-redis redis-cli HGET $key $field 2>$null
    return ([string]$out).Trim()
}
function Get-ZCard([string]$key) {
    $out = & docker exec my-redis redis-cli ZCARD $key 2>$null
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

# 挂一件拍品并开拍（100 元起拍、10 元步长），返回 goodsId。
# 同一房间同一时刻只能有一件「竞拍中」，调用方需保证上一件已终结或未开拍。
function New-StartedGoods([string]$goodsName) {
    $gid = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = $goodsName; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token).Json.data
    if (-not $gid) { throw "挂拍品失败：$goodsName" }
    $st = Invoke-Case POST "$root/goods/$gid/start" $null $Anchor.Token
    if ($st.Status -ne 200) { throw "开拍失败 goodsId=$gid HTTP=$($st.Status) msg=$($st.Json.msg)" }
    return $gid
}

# 跑一次模拟器并解析它最后一行 SIM 键值。
# 模拟器只输出 ASCII 键值，PowerShell 解析不会被控制台代码页弄乱中文。
function Run-Simulator([string[]]$simArgs) {
    $out = & java $simPath @simArgs 2>&1
    $text = @($out | ForEach-Object { "$_" })
    $line = $text | Where-Object { $_ -like 'SIM *' } | Select-Object -Last 1
    if (-not $line) {
        Write-Host '模拟器无 SIM 输出：'
        $text | Select-Object -Last 10 | ForEach-Object { Write-Host "  $_" }
        throw '模拟器未返回 SIM 汇总行'
    }
    Write-Host "模拟器  $line"
    # 建连失败诊断等进度行原样透出，便于压测现场归因
    $text | Where-Object { $_ -like 'PROGRESS *' } | ForEach-Object { Write-Host "进度  $_" }
    $h = @{}
    foreach ($kv in ($line -split ' ')) {
        if ($kv -match '=') {
            $p = $kv -split '=', 2
            $h[$p[0]] = $p[1]
        }
    }
    return $h
}

# ---- 准备：主播 + 扇出令牌 + 房间开播 -----------------------------------------
$Anchor = New-Account 'smoke_load_anchor' 1
$FanBidder = New-Account 'smoke_load_fan' 0

$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '模拟器压测直播间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = [long](Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
$s1 = Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token
if ($s1.Status -ne 200) { throw "房间开播失败 HTTP=$($s1.Status) msg=$($s1.Json.msg)" }

$runTag = [guid]::NewGuid().ToString('N').Substring(0, 6)
$userPrefix = "loadsim_${runTag}_"
Write-Output "准备  房间 roomCode=$roomCode roomId=$roomId；扇出场景=$FanoutViewers 连接 × $FanoutBids 出价；模拟场景=$Viewers 连接 + $Bidders 出价者 × ${DurationSec}s（间隔 ${BidIntervalMs}ms）；模拟账号前缀=$userPrefix"

# ---- 场景 1：扇出验证（独立拍品）---------------------------------------------
$fanGoodsId = $null
$fanAccepted = 0
$fanRequests = 0
if (-not $SkipFanout) {
    Write-Output ''
    Write-Output '---- 场景 1 扇出验证（扇出拍品，100 元起拍）----'
    $fanGoodsId = New-StartedGoods '扇出验证拍品'
    $fan = Run-Simulator @('fanout', $root, $wsRoot, "$roomId", "$fanGoodsId", "$FanoutViewers", "$FanoutBids", $FanBidder.Token, '10000', '1000')
    $fanAccepted = [int]$fan['accepted']
    $fanRequests = [int]$fan['bids']
    Write-Output "指标  拍品=$fanGoodsId；建连 p50=$($fan['connectP50Ms'])ms p99=$($fan['connectP99Ms'])ms（重试 $($fan['connectRetries'])）；出价 $FanoutBids 手 accepted=$fanAccepted（p50=$($fan['bidP50Ms'])ms）；事件 收到=$($fan['totalBidEvents'])/期望=$($fan['expectedBidEvents'])（送达 $($fan['deliveredPct'])%）min=$($fan['minEventsPerConn'])"
    Report '扇出：观众连接全部建立' ("$($fan['connected'])" -eq "$FanoutViewers") "connected=$($fan['connected'])/$FanoutViewers connectFailed=$($fan['connectFailed']) 重试=$($fan['connectRetries']) 建连p50=$($fan['connectP50Ms'])ms p99=$($fan['connectP99Ms'])ms"
    Report '扇出：串行有效出价全部被接受' ($fanAccepted -eq $FanoutBids) "accepted=$fanAccepted/$FanoutBids"
    Report '扇出：每条连接都收到全部出价事件' ($fan['minEventsPerConn'] -eq "$fanAccepted" -and $fan['zeroEventConns'] -eq '0') "minEventsPerConn=$($fan['minEventsPerConn']) zeroEventConns=$($fan['zeroEventConns'])"
    Report '扇出：事件总量 == 成功出价数 × 在线连接数' ($fan['totalBidEvents'] -eq $fan['expectedBidEvents']) "收到=$($fan['totalBidEvents']) 期望=$($fan['expectedBidEvents']) 送达=$($fan['deliveredPct'])%"
    Report '扇出：无连接错误' ($fan['errorEvents'] -eq '0') "errorEvents=$($fan['errorEvents'])"

    # 扇出拍品收尾：先读 Redis 热态/榜单（对账要用），再立刻白盒终结。
    # 顺序关键：SIM 行返回时距最后一手约 2.4s，距 10s 自然落锤还有余量；
    # 先 update status=4 断掉落锤扫描候选，再 DEL Redis 键——反过来会留下一瞬「DB 还在竞拍中但热态没了」的窗口。
    Write-Output ''
    Write-Output '---- 对账与终结（扇出拍品）----'
    $fanStateKey = "bid:goods:$fanGoodsId"
    $fanRankKey = "bid:rank:$fanGoodsId"
    $fanRedisPrice = Get-RedisHash $fanStateKey 'price'
    $fanRedisCount = Get-RedisHash $fanStateKey 'count'
    $fanZcard = Get-ZCard $fanRankKey
    Invoke-MySql "update auction_goods set status=4 where goods_id = $fanGoodsId"
    & docker exec my-redis redis-cli DEL $fanStateKey $fanRankKey 2>$null | Out-Null

    $fanDbValid = [long](Get-MySqlScalar "select count(*) from bid_record where goods_id=$fanGoodsId and status=1")
    $fanDbRejected = [long](Get-MySqlScalar "select count(*) from bid_record where goods_id=$fanGoodsId and status=0")
    $fanDbMaxFen = [long](Get-MySqlScalar "select round(max(bid_price)*100) from bid_record where goods_id=$fanGoodsId and status=1")
    Report '扇出对账：DB 有效流水数 == accepted' ($fanDbValid -eq $fanAccepted) "DB有效=$fanDbValid accepted=$fanAccepted"
    Report '扇出对账：无被拒流水' ($fanDbRejected -eq 0) "DB被拒=$fanDbRejected"
    Report '扇出对账：Redis 热态次数/价格与 DB 一致' ($fanRedisCount -eq "$fanAccepted" -and $fanRedisPrice -eq "$fanDbMaxFen") "热态count=$fanRedisCount price=$fanRedisPrice DB最高=$fanDbMaxFen 分"
    Report '扇出对账：ZSet 仅 1 个有效出价人' ($fanZcard -eq '1') "ZCARD=$fanZcard"
    Write-Output "终结  扇出拍品 $fanGoodsId 已置流拍（status=4）并删除 Redis 热态/榜单键，防止自然落锤干扰模拟场景"
}

# ---- 场景 2：混合压测（独立拍品，刚开拍即跑）---------------------------------
Write-Output ''
Write-Output '---- 场景 2 混合压测（混合拍品，100 元起拍）----'
$simGoodsId = New-StartedGoods '混合压测拍品'
$sim = Run-Simulator @('simulate', $root, $wsRoot, "$roomId", "$simGoodsId", "$Viewers", "$Bidders", "$($DurationSec * 1000)", "$BidIntervalMs", '10000', '1000', $userPrefix, 'pass1234')
Write-Output "指标  拍品=$simGoodsId；准备账号 $($sim['prepareMs'])ms；建连 p50=$($sim['connectP50Ms'])ms p99=$($sim['connectP99Ms'])ms（重试 $($sim['connectRetries'])）；请求=$($sim['requests'])（accepted=$($sim['accepted']) low=$($sim['low']) dup=$($sim['dup']) other=$($sim['other']) 5xx=$($sim['http5xx']) exc=$($sim['exc'])）；吞吐=$($sim['rps']) req/s、$($sim['acceptedRps']) accepted/s；出价延迟 p50=$($sim['bidP50Ms'])ms p95=$($sim['bidP95Ms'])ms p99=$($sim['bidP99Ms'])ms max=$($sim['bidMaxMs'])ms；事件 收到=$($sim['receivedBidEvents'])/期望=$($sim['expectedBidEvents'])（$($sim['deliveredPct'])%）min=$($sim['minEventsPerConn']) zero=$($sim['zeroEventConns'])"

Report '模拟：观众连接全部建立' ("$($sim['connected'])" -eq "$Viewers") "connected=$($sim['connected'])/$Viewers connectFailed=$($sim['connectFailed']) 重试=$($sim['connectRetries']) 建连p50=$($sim['connectP50Ms'])ms p99=$($sim['connectP99Ms'])ms"
Report '模拟：确有有效出价成交' ([int]$sim['accepted'] -gt 0) "requests=$($sim['requests']) accepted=$($sim['accepted']) low=$($sim['low']) elapsedMs=$($sim['elapsedMs'])"
Report '模拟：无异常响应（other/http5xx/exc/dup 均为 0）' ($sim['other'] -eq '0' -and $sim['http5xx'] -eq '0' -and $sim['exc'] -eq '0' -and $sim['dup'] -eq '0') "other=$($sim['other']) 5xx=$($sim['http5xx']) exc=$($sim['exc']) dup=$($sim['dup'])"
Report '模拟：每条连接都收到事件（无零事件连接）' ($sim['zeroEventConns'] -eq '0' -and [int]$sim['minEventsPerConn'] -gt 0) "minEventsPerConn=$($sim['minEventsPerConn']) zeroEventConns=$($sim['zeroEventConns'])"
Report '模拟：事件送达率 ≥ 99.5%' ([double]$sim['deliveredPct'] -ge 99.5) "收到=$($sim['receivedBidEvents']) 期望=$($sim['expectedBidEvents']) 送达=$($sim['deliveredPct'])%"

# ---- 场景 3：三方对账（混合拍品）---------------------------------------------
Write-Output ''
Write-Output '---- 对账：HTTP 响应 ↔ Redis 热态/榜单 ↔ MySQL 流水（混合拍品）----'
$simAccepted = [int]$sim['accepted']
$simLow = [int]$sim['low']
$simStateKey = "bid:goods:$simGoodsId"
$simRankKey = "bid:rank:$simGoodsId"

$dbValid = [long](Get-MySqlScalar "select count(*) from bid_record where goods_id=$simGoodsId and status=1")
$dbRejected = [long](Get-MySqlScalar "select count(*) from bid_record where goods_id=$simGoodsId and status=0")
$dbMaxFen = [long](Get-MySqlScalar "select round(max(bid_price)*100) from bid_record where goods_id=$simGoodsId and status=1")
$dbUsers = [long](Get-MySqlScalar "select count(distinct user_id) from bid_record where goods_id=$simGoodsId and status=1")

$redisPrice = Get-RedisHash $simStateKey 'price'
$redisCount = Get-RedisHash $simStateKey 'count'
$zcard = Get-ZCard $simRankKey

Report '对账：DB 有效流水数 == 压测 accepted 总数' ($dbValid -eq $simAccepted) "DB有效=$dbValid accepted=$simAccepted"
Report '对账：DB 被拒流水数 == 压测 low 总数' ($dbRejected -eq $simLow) "DB被拒=$dbRejected low=$simLow"
Report '对账：Redis 热态次数 == accepted 总数' ($redisCount -eq "$simAccepted") "热态count=$redisCount accepted=$simAccepted"
Report '对账：Redis 当前价 == DB 最高有效出价（分）' ($redisPrice -eq "$dbMaxFen") "热态price=$redisPrice DB最高=$dbMaxFen 分"
$expectedMaxFen = 10000 + ([int]$sim['requests']) * 1000
Report '对账：Redis 当前价 == 最高请求价（严格递增序列末端）' ($redisPrice -eq "$expectedMaxFen") "热态price=$redisPrice 期望=$expectedMaxFen 分"
Report '对账：ZSet 成员数 == DB 有效出价人数' ($zcard -eq "$dbUsers") "ZCARD=$zcard DB人数=$dbUsers"
Report '对账：有效出价人数不超过出价账号总数' ($dbUsers -le $Bidders) "有效出价人=$dbUsers 出价账号=$Bidders"

# ---- 清理 -------------------------------------------------------------------
$goodsIds = @()
if ($fanGoodsId) { $goodsIds += $fanGoodsId }
$goodsIds += $simGoodsId
$goodsList = $goodsIds -join ','
$delArgs = @('exec', 'my-redis', 'redis-cli', 'DEL')
foreach ($gid in $goodsIds) { $delArgs += "bid:goods:$gid"; $delArgs += "bid:rank:$gid" }
Invoke-MySql "update auction_goods set status=4 where room_id = $roomId"
Invoke-MySql "delete from auction_order where room_id = $roomId"
Invoke-MySql "delete from bid_record where goods_id in ($goodsList)"
Invoke-MySql "delete from auction_goods where room_id = $roomId"
Invoke-MySql "delete from live_room where room_code = '$roomCode'"
Invoke-MySql "delete from user_account where username like '$userPrefix%'"
& docker @delArgs 2>$null | Out-Null
Write-Output "清理  已删除房间 $roomCode、拍品 $goodsList、压测流水与 $Bidders 个模拟账号；幂等键 bid:req:* 由 5 分钟 TTL 自动过期"

Write-Output ''
Write-Output "汇总  通过=$pass  失败=$fail"
if ($fail -gt 0) { exit 1 }
exit 0
