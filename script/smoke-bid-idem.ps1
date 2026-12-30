# ============================================================================
# 阶段1-3/b3 冒烟测试：出价幂等双层防线（SETNX + uk_request_id）
#
# 验的是"同一个 requestId 只生效一次"这条链路的两道防线：
#   第一道（快）：Redis SETNX bid:req:{id} EX 300，在 FCALL 推进热态之前秒拒重复——
#                 重复请求不得抬高 price、不得递增 count、不得多落一条流水；
#   第二道（可靠）：DB uk_request_id 兜底。删掉 Redis 去重键模拟"主从切换丢 key"，
#                 同 requestId 再出价时 SETNX 放行、FCALL 推进、insert 命中唯一索引 → 40908。
#   去重是按 requestId 而非全拒：换一个 requestId 的合法加价照常成功。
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

function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'"
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}

# 显式携带 requestId 出价（幂等测试要精确控制幂等号，不能像 smoke-bid 那样每次 NewGuid）
function BidWithReq($token, $goodsId, $price, $requestId) {
    $body = @{ bidPrice = $price; requestId = $requestId; clientTime = [DateTimeOffset]::Now.ToUnixTimeMilliseconds() }
    return Invoke-Case POST "$root/goods/$goodsId/bid" $body $token
}

# ---- 准备：主播 + 观众，房间 + 拍品，开播，开拍 g1 ---------------------------
$Anchor = New-Account 'smoke_idem_anchor' 1
$Aud    = New-Account 'smoke_idem_aud'    0

$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '幂等冒烟直播间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
$g1 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '幂等冒烟拍品'; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token).Json.data
if (-not $g1) { throw '挂拍品失败，无法继续' }
Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
Invoke-Case POST "$root/goods/$g1/start" $null $Anchor.Token | Out-Null
$key1 = "bid:goods:$g1"
$R1 = [guid]::NewGuid().ToString()
$R2 = [guid]::NewGuid().ToString()
Write-Output "准备  roomCode=$roomCode roomId=$roomId g1=$g1 / 观众=$($Aud.UserId)"
Write-Output "准备  R1=$R1  R2=$R2"

# ---- 1 第一道防线：SETNX 秒拒重复，且不推进热态 ------------------------------
$r = BidWithReq $Aud.Token $g1 110 $R1
Report '首次出价 R1=110 成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and [double]$r.Json.data.currentPrice -eq 110 -and $r.Json.data.bidCount -eq 1) "current=$($r.Json.data.currentPrice) count=$($r.Json.data.bidCount)"
Report 'Redis 去重键 bid:req:R1 已写入' ((Get-RedisRaw @('EXISTS', "bid:req:$R1")) -eq '1') "exists=$(Get-RedisRaw @('EXISTS', "bid:req:$R1"))"
$ttl = [int](Get-RedisRaw @('TTL', "bid:req:$R1"))
Report 'Redis 去重键带 TTL（0<TTL<=300）' ($ttl -gt 0 -and $ttl -le 300) "ttl=$ttl"

$r = BidWithReq $Aud.Token $g1 110 $R1
Report '重复提交同 R1 被秒拒 40908' ($r.Status -eq 409 -and $r.Json.code -eq 40908) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"
Report '重复未推进热态 price 仍=11000分' ((Get-RedisHash $key1 'price') -eq '11000') "price=$(Get-RedisHash $key1 'price')"
Report '重复未递增 count 仍=1' ((Get-RedisHash $key1 'count') -eq '1') "count=$(Get-RedisHash $key1 'count')"
$cntR1 = [int]((Invoke-MySqlQuery "select count(*) from bid_record where request_id='$R1'").Trim())
Report 'R1 只落 1 条流水（重复未多写）' ($cntR1 -eq 1) "count=$cntR1"

# ---- 2 去重按 requestId：换一个 id 的合法加价照常成功 ------------------------
$r = BidWithReq $Aud.Token $g1 120 $R2
Report '换 R2 加价 120 成功 count=2' ($r.Status -eq 200 -and [double]$r.Json.data.currentPrice -eq 120 -and $r.Json.data.bidCount -eq 2) "current=$($r.Json.data.currentPrice) count=$($r.Json.data.bidCount)"

# ---- 3 第二道防线：删 Redis 去重键模拟丢 key，靠 uk_request_id 兜底 ----------
Get-RedisRaw @('DEL', "bid:req:$R2") | Out-Null
$r = BidWithReq $Aud.Token $g1 130 $R2
Report 'SETNX 丢键后同 R2 再出价被 DB 唯一键兜底 40908' ($r.Status -eq 409 -and $r.Json.code -eq 40908) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"
$cntR2 = [int]((Invoke-MySqlQuery "select count(*) from bid_record where request_id='$R2'").Trim())
Report 'R2 仍只 1 条有效流水（重复未落库）' ($cntR2 -eq 1) "count=$cntR2"

# ---- 清理：删业务数据与热态、去重键，保证可重复执行 --------------------------
Invoke-MySql "delete from bid_record where room_id=$roomId"
Invoke-MySql "delete from auction_goods where room_id=$roomId"
Invoke-MySql "delete from live_room where room_code='$roomCode'"
& docker exec $redisC redis-cli DEL $key1 "bid:req:$R1" "bid:req:$R2" 2>$null | Out-Null

# ---- 汇总 -------------------------------------------------------------------
Write-Output ''
Write-Output "========== 幂等冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
