# ============================================================================
# 阶段1-2/r5 冒烟测试：拍品开拍动作
#
# 验的是开拍的完整前置链路与用户拍板的三个语义：
#   房间必须直播中（未开播开拍 40903）；
#   同房互斥，一次只拍一个（已有竞拍中拍品时开拍第二个 40904）；
#   开拍只认卖家本人（观众/隔壁商家/运营一律 403，运营无开拍特权）；
#   正常开拍后 status=1、current_price 重置为 start_price、三个时间写全、
#   房间 current_goods_id 被回写（跨域命令 + 本地事务）；
#   重复开拍 40902。
#
# HttpClient 而非 Invoke-WebRequest：PS 5.1 收 401 会把正文交给认证模块消费掉读出 0 字节。
# 角色怎么来：注册接口没有 role 字段，由脚本改库模拟"后台授权"，改完重新登录领新令牌。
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

function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'"
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}

# ---- 准备：四个账号 ---------------------------------------------------------
$Anchor  = New-Account 'smoke_start_anchor'  1   # 主播/卖家（拍品与房间的主人）
$Anchor2 = New-Account 'smoke_start_anchor2' 1   # 隔壁商家（验归属 403）
$Op      = New-Account 'smoke_start_op'      2   # 运营（验开拍无特权 403）
$Aud     = New-Account 'smoke_start_aud'     0   # 观众

# ---- 准备：建房 + 挂两个拍品（此时房间尚未开播）-----------------------------
# 挂拍品只校验房间存在（r4），不要求直播中 —— 商家先挂好拍品再开播是正常流程。
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '开拍冒烟直播间' } $Anchor.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '建房失败，无法继续' }
$roomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
$g1 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '开拍冒烟拍品1'; startPrice = 100.00; stepPrice = 10.00; durationSeconds = 300 } $Anchor.Token).Json.data
$g2 = (Invoke-Case POST "$root/goods" @{ roomId = $roomId; goodsName = '开拍冒烟拍品2'; startPrice = 200.00; stepPrice = 20.00; durationSeconds = 300 } $Anchor.Token).Json.data
if (-not $g1 -or -not $g2) { throw '挂拍品失败，无法继续' }
Write-Output "准备  roomCode=$roomCode roomId=$roomId g1=$g1 g2=$g2 / 主播=$($Anchor.UserId) 隔壁=$($Anchor2.UserId) 运营=$($Op.UserId) 观众=$($Aud.UserId)"

# ---- 1 房间未开播就开拍：409/40903 ------------------------------------------
$r = Invoke-Case POST "$root/goods/$g1/start" $null $Anchor.Token
Report '房间未直播中开拍被拒' ($r.Status -eq 409 -and $r.Json.code -eq 40903) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"

# ---- 开播房间（后续用例的前置）----------------------------------------------
$r = Invoke-Case POST "$root/rooms/$roomCode/start" $null $Anchor.Token
Report '主播开播房间成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"

# ---- 2 开拍权限闸门：观众/隔壁商家/运营一律 403（开拍只认卖家本人）-----------
$r = Invoke-Case POST "$root/goods/$g1/start" $null $Aud.Token
Report '观众开拍被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Invoke-Case POST "$root/goods/$g1/start" $null $Anchor2.Token
Report '隔壁商家开拍他人拍品被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) msg=$($r.Json.msg)"
$r = Invoke-Case POST "$root/goods/$g1/start" $null $Op.Token
Report '运营开拍他人拍品被拒（开拍只认卖家）' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 3 开拍不存在的拍品：404/40401 ------------------------------------------
$r = Invoke-Case POST "$root/goods/99999999/start" $null $Anchor.Token
Report '开拍不存在拍品返回404' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 4 主播正常开拍 g1：状态/价格/时间/房间回写 ------------------------------
$r = Invoke-Case POST "$root/goods/$g1/start" $null $Anchor.Token
Report '主播开拍自己的拍品成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
$d = (Invoke-Case GET "$root/goods/$g1" $null $null).Json.data
Report '开拍后 status=1' ($d.status -eq 1) "status=$($d.status)"
Report 'current_price 重置为 start_price' ($d.currentPrice -eq $d.startPrice) "current=$($d.currentPrice) start=$($d.startPrice)"
Report '三个开拍时间已写全' ($d.plannedStartTime -and $d.actualStartTime -and $d.plannedEndTime) "planned=$($d.plannedStartTime) actual=$($d.actualStartTime) end=$($d.plannedEndTime)"
Report 'planned_end 晚于 actual_start（时长已加算）' ($d.plannedEndTime -gt $d.actualStartTime) "end=$($d.plannedEndTime) start=$($d.actualStartTime)"
$rd = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data
Report '房间 current_goods_id 已回写为 g1' ($rd.currentGoodsId -eq $g1) "currentGoodsId=$($rd.currentGoodsId) g1=$g1"

# ---- 5 重复开拍 g1：409/40902 ------------------------------------------------
$r = Invoke-Case POST "$root/goods/$g1/start" $null $Anchor.Token
Report '重复开拍返回409' ($r.Status -eq 409 -and $r.Json.code -eq 40902) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 6 互斥：g1 竞拍中时开拍同房 g2 → 409/40904 -----------------------------
$r = Invoke-Case POST "$root/goods/$g2/start" $null $Anchor.Token
Report '同房开拍第二个拍品被拒（互斥）' ($r.Status -eq 409 -and $r.Json.code -eq 40904) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"

# ---- 清理：删本房间拍品与房间（g1 竞拍中删不掉，走库清），保证可重复执行 ------
Invoke-MySql "delete from auction_goods where room_id=$roomId"
Invoke-MySql "delete from live_room where room_code='$roomCode'"

# ---- 汇总 -------------------------------------------------------------------
Write-Output ''
Write-Output "========== 开拍冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
