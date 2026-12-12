# ============================================================================
# 阶段1-3/b6 冒烟测试：防绝杀顺延（soft close）
#
# 验的是"临近结束的有效出价会把结束时刻往后推"这条链路：
#   播种：开拍后热态带 protectMillis=15000 与 maxEndMillis=原始结束+120s；
#   未临近：距结束远超保护窗口时出价，结束时刻不动；
#   临近：距结束不足保护窗口时出价，结束时刻被推到 now+保护窗口；
#   封顶：结束时刻不得越过 maxEndMillis，到顶后不再变化；
#   过期不被复活：已过期的拍品，迟到的出价仍被拒（顺延判断在过期判断之后）；
#   被拒不顺延：加价不足的出价不改变结束时刻；
#   回传：响应里的 endTime 与 Redis 里的 endMillis 对得上（前端倒计时靠它）。
#
# 白盒手法说明：场景 C/E 用 redis-cli 直接改热态的 endMillis / maxEndMillis，
# 把"距结束不足保护窗口"和"即将触顶"这两个状态精确造出来。
# 等真实时间自然流逝既慢又不精确（每次跑结果都会漂），改热态是测试手段而非绕过校验——
# 被验的是 Lua 的判定逻辑，它读的就是这几个字段。
# ============================================================================

$ErrorActionPreference = 'Stop'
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
function Get-RedisHash([string]$key, [string]$field) {
    $out = & docker exec my-redis redis-cli HGET $key $field 2>$null
    return ([string]$out).Trim()
}
function Set-RedisHash([string]$key, [string]$field, [string]$value) {
    & docker exec my-redis redis-cli HSET $key $field $value 2>$null | Out-Null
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

function New-Auction([string]$title, [double]$startYuan, [double]$stepYuan, [int]$durationSec) {
    $r = Invoke-Case POST "$root/rooms" @{ roomTitle = $title } $Anchor.Token
    $roomCode = $r.Json.data
    if (-not $roomCode) { throw "建房失败：$title" }
    $roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
    $g = (Invoke-Case POST "$root/goods" @{
            roomId = $roomId; goodsName = $title; startPrice = $startYuan
            stepPrice = $stepYuan; durationSeconds = $durationSec
        } $Anchor.Token).Json.data
    if (-not $g) { throw "挂拍品失败：$title" }
    Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token | Out-Null
    $s = Invoke-Case POST "$root/goods/$g/start" $null $Anchor.Token
    if ($s.Status -ne 200) { throw "开拍失败：$title HTTP=$($s.Status) code=$($s.Json.code) msg=$($s.Json.msg)" }
    $script:roomIds += $roomId
    $script:roomCodes += $roomCode
    $script:goodsIds += $g
    return [pscustomobject]@{ GoodsId = $g; Key = "bid:goods:$g" }
}

# 期望的顺延参数，与 application.yml 的 auction.anti-snipe 保持一致。
# PS 5.1 不认 15000L 这种字面量后缀（会当成字符串），显式转 long。
$PROTECT_MS = [long]15000
$MAX_EXTEND_MS = [long]120000

$roomIds = @(); $roomCodes = @(); $goodsIds = @()

$Anchor = New-Account 'smoke_snipe_anchor' 1
$Aud    = New-Account 'smoke_snipe_aud'    0
Write-Output "准备  主播=$($Anchor.UserId) 观众=$($Aud.UserId) 保护窗口=${PROTECT_MS}ms 最大顺延=${MAX_EXTEND_MS}ms"

# ============================================================================
# 1 播种：热态带防绝杀参数
# ============================================================================
Write-Output ''
Write-Output '---------- 1 播种防绝杀参数 ----------'
$a = New-Auction '防绝杀播种拍品' 100.00 10.00 300
$g = $a.GoodsId; $key = $a.Key
$end0   = [long](Get-RedisHash $key 'endMillis')
$protect = [long](Get-RedisHash $key 'protectMillis')
$maxEnd  = [long](Get-RedisHash $key 'maxEndMillis')
Report '热态已播种 protectMillis=15000' ($protect -eq $PROTECT_MS) "protectMillis=$protect"
Report '热态已播种 maxEndMillis=原始结束+120s' ($maxEnd -eq ($end0 + $MAX_EXTEND_MS)) "maxEnd=$maxEnd end=$end0 差=$($maxEnd - $end0)"

# ============================================================================
# 2 未临近结束：结束时刻不动
# ============================================================================
Write-Output ''
Write-Output '---------- 2 未临近结束（距结束约 300s）----------'
$r = Bid $Aud.Token $g 110
$endAfter = [long](Get-RedisHash $key 'endMillis')
Report '未临近时出价成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
Report '未临近时结束时刻不变' ($endAfter -eq $end0) "before=$end0 after=$endAfter"
# 注意 .NET 与 Java 的格式符不同：毫秒在 .NET 是 fff，在 Jackson 是 SSS。
# 写成 SSS 不会报错，而是把 ".SSS" 当字面量原样输出，断言就会恒失败。
$expectTime = [DateTimeOffset]::FromUnixTimeMilliseconds($end0).ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss.fff')
Report '响应 endTime 等于原结束时刻' ($r.Json.data.endTime -eq $expectTime) "endTime=$($r.Json.data.endTime) 期望=$expectTime"

# ============================================================================
# 3 临近结束：结束时刻被推到 now+保护窗口
# ============================================================================
Write-Output ''
Write-Output '---------- 3 临近结束（把 endMillis 改到 8 秒后）----------'
$now = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
Set-RedisHash $key 'endMillis' ($now + 8000)
$before = [long](Get-RedisHash $key 'endMillis')
$t1 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$r = Bid $Aud.Token $g 120
$t2 = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$after = [long](Get-RedisHash $key 'endMillis')
Report '临近时出价成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status) code=$($r.Json.code)"
Report '临近时结束时刻被顺延' ($after -gt $before) "before=$before after=$after"
# newEnd 必须是「出价受理时刻 + 保护窗口」，受理时刻落在 [t1, t2] 之间，故用区间夹逼。
Report '顺延后结束时刻 = 受理时刻 + 保护窗口' ($after -ge ($t1 + $PROTECT_MS - 300) -and $after -le ($t2 + $PROTECT_MS + 300)) "after=$after 允许区间=[$($t1 + $PROTECT_MS - 300), $($t2 + $PROTECT_MS + 300)]"
$expectTime2 = [DateTimeOffset]::FromUnixTimeMilliseconds($after).ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss.fff')
Report '响应 endTime 与 Redis endMillis 一致' ($r.Json.data.endTime -eq $expectTime2) "endTime=$($r.Json.data.endTime) 期望=$expectTime2"

# ============================================================================
# 4 被拒的出价不顺延
# ============================================================================
Write-Output ''
Write-Output '---------- 4 加价不足的出价不顺延 ----------'
$before = [long](Get-RedisHash $key 'endMillis')
$r = Bid $Aud.Token $g 125          # 当前 120，需 >= 130
$after = [long](Get-RedisHash $key 'endMillis')
Report '加价不足被拒 40907' ($r.Status -eq 409 -and $r.Json.code -eq 40907) "code=$($r.Json.code)"
Report '被拒的出价不改变结束时刻' ($after -eq $before) "before=$before after=$after"

# ============================================================================
# 5 封顶：不得越过 maxEndMillis，到顶后不再变化
# ============================================================================
Write-Output ''
Write-Output '---------- 5 顺延封顶 ----------'
$now = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
Set-RedisHash $key 'maxEndMillis' ($now + 12000)     # 封顶设得比 now+保护窗口 更近
Set-RedisHash $key 'endMillis'    ($now + 10000)     # 距结束 10s < 保护窗口
$cap = [long](Get-RedisHash $key 'maxEndMillis')
$r = Bid $Aud.Token $g 130
$after1 = [long](Get-RedisHash $key 'endMillis')
Report '触顶那一次被截断到 maxEndMillis' ($after1 -eq $cap) "end=$after1 maxEnd=$cap"
$r = Bid $Aud.Token $g 140
$after2 = [long](Get-RedisHash $key 'endMillis')
Report '到顶后再出价，结束时刻不再变化' ($after2 -eq $after1) "第一次=$after1 第二次=$after2"
Report '结束时刻始终未越过封顶' ($after2 -le $cap) "end=$after2 maxEnd=$cap"

# ============================================================================
# 6 过期不被复活：顺延判断必须在过期判断之后
# ============================================================================
Write-Output ''
Write-Output '---------- 6 已过期的拍品不被顺延复活 ----------'
$b = New-Auction '防绝杀过期拍品' 50.00 5.00 1
$g2 = $b.GoodsId; $key2 = $b.Key
Start-Sleep -Seconds 2
$endExpired = [long](Get-RedisHash $key2 'endMillis')
$r = Bid $Aud.Token $g2 55
$endAfterExpired = [long](Get-RedisHash $key2 'endMillis')
Report '已过期出价被拒 40906' ($r.Status -eq 409 -and $r.Json.code -eq 40906) "HTTP=$($r.Status) code=$($r.Json.code)"
Report '已过期的结束时刻不被改写' ($endAfterExpired -eq $endExpired) "before=$endExpired after=$endAfterExpired"

# ---- 清理 -------------------------------------------------------------------
Invoke-MySql "delete from bid_record where room_id in ($($roomIds -join ','))"
Invoke-MySql "delete from auction_goods where room_id in ($($roomIds -join ','))"
Invoke-MySql "delete from live_room where room_code in ($((($roomCodes | ForEach-Object { "'$_'" }) -join ',')))"
foreach ($id in $goodsIds) { & docker exec my-redis redis-cli DEL "bid:goods:$id" 2>$null | Out-Null }

Write-Output ''
Write-Output "========== 防绝杀顺延冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
