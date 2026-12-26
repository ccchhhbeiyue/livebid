# ============================================================================
# 阶段1-2 冒烟测试：直播间生命周期
#
# 当前覆盖 r1（创建 + 详情）与 r2（开播/下播状态机）：
#   匿名/观众写被拒（401、403），商家/运营可建房；
#   anchorId 取自令牌而非请求体（IDOR 防线，body 注入必须被忽略）；
#   status 注入必须被忽略（新建房间只能"未开播"）；
#   roomCode 是 8 位、剔除易混字符的随机短码，两次创建不重复；
#   详情公开读（匿名 200），不存在的房间号 404/40401；
#   状态机 0→1→2 单向：重复开播 40901、已结束 40902、未开播下播 40903；
#   开播只认主播本人（运营也 403），下播运营可强制（用户拍板的审核权）；
#   2-3 流地址：创建时注入 streamUrl 必须被忽略；开播写入
#   {webrtcBaseUrl}/{roomCode}，下播与运营强制下播都要清空（防旧地址残留连上别人的流）；
#   r3 广场分页：status 筛选、在线人数降序（改库模拟 Redis 回写）、
#   翻页 total/pages 一致、非法 status=9 与 pageSize=1000 都 400；
#   r4 跨域契约：往不存在的房间挂拍品 400/40001，真实房间可挂
#   （在 RoomQueryApi 的实现方这里验证契约生效）。
#
# HttpClient 而非 Invoke-WebRequest：PS 5.1 收 401 会把正文交给认证模块消费掉，
#   读出 0 字节；本脚本要断言 401 的业务码，必须用 HttpClient。
# 角色怎么来：注册接口没有 role 字段，由脚本改库模拟"后台授权"，
#   改完重新登录领新令牌（角色是签发时快照）。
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

# 返回单个标量（-N 去表头，concat 成单列避开 tab 解析）
function Get-MySqlScalar([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-N', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & $mysql @q 2>$null
    $ErrorActionPreference = $prevEap
    return ([string]($out | Where-Object { $_ -match '\S' } | Select-Object -First 1)).Trim()
}

# 注册（重跑返回重复码，忽略）→ 改库授权 → 登录领令牌
function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'"
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}

# ---- 准备：四个账号 ---------------------------------------------------------
$Anchor  = New-Account 'smoke_room_anchor'  1   # 商家（主播）
$Anchor2 = New-Account 'smoke_room_anchor2' 1   # 隔壁商家（验证碰别人房间 403）
$Op      = New-Account 'smoke_room_op'      2   # 运营
$Aud     = New-Account 'smoke_room_aud'     0   # 观众
Write-Output "准备  商家 userId=$($Anchor.UserId) / 商家2 userId=$($Anchor2.UserId) / 运营 userId=$($Op.UserId) / 观众 userId=$($Aud.UserId)"

$createdCodes = @()   # 本脚本创建的房间号，结尾清库保证可重复执行

# 基线清理：删掉冒烟账号名下可能残留的房间（上次异常退出没走到结尾清理时），
# 保证 r3 的 total 断言有确定的干净起点
Invoke-MySql "delete from live_room where anchor_id in (select user_id from user_account where username like 'smoke_room%')"

# ---- 1 写操作的认证与角色闸门 ------------------------------------------------
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '匿名试图建房' } $null
Report '匿名创建被拒' ($r.Status -eq 401 -and $r.Json.code -eq 40102) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '观众试图建房' } $Aud.Token
Report '观众创建被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 2 详情是公开读：匿名可访问，查无此房 404/40401（而非 401）--------------
$r = Invoke-Case GET "$root/rooms/NOSUCHCD" $null $null
Report '匿名查不存在房间返回404' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 3 商家创建：anchorId/status 注入必须被忽略 ------------------------------
$body = [ordered]@{ roomTitle = '冒烟直播间A'; coverImg = 'http://img.example/a.png' }
$body.anchorId = 999999   # 故意注入：试图把主播写成别人
$body.status   = 1        # 故意注入：试图凭空造一个"直播中"
$body.streamUrl = 'http://evil.example/fake'   # 故意注入：2-3 流地址只能平台开播时分配
$r = Invoke-Case POST "$root/rooms" $body $Anchor.Token
$code1 = $r.Json.data
Report '商家创建房间成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $code1) "roomCode=$code1"
if (-not $code1) { throw '创建未返回 roomCode，后续用例无法继续' }
$createdCodes += $code1

Report '房间号为8位' ($code1.Length -eq 8) "roomCode=$code1"
Report '房间号不含易混字符0O1I' ($code1 -cmatch '^[2-9A-HJ-NP-Z]{8}$') "roomCode=$code1"

$d = Invoke-Case GET "$root/rooms/$code1" $null $null
Report 'anchorId 取自令牌而非请求体' ($d.Json.data.anchorId -eq $Anchor.UserId) "body 塞 999999，落库 anchorId=$($d.Json.data.anchorId)，令牌 userId=$($Anchor.UserId)"
Report 'status 注入被忽略（新房间未开播）' ($d.Json.data.status -eq 0) "status=$($d.Json.data.status)"
Report 'streamUrl 注入被忽略（新建房间无流地址）' ($null -eq $d.Json.data.streamUrl) "streamUrl=$($d.Json.data.streamUrl)"
Report '标题与封面如实落库' ($d.Json.data.roomTitle -eq '冒烟直播间A' -and $d.Json.data.coverImg -eq 'http://img.example/a.png') "roomTitle=$($d.Json.data.roomTitle)"

# ---- 4 房间号不重复：连开两个 ------------------------------------------------
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '冒烟直播间B' } $Anchor.Token
$code2 = $r.Json.data
$createdCodes += $code2
Report '第二次创建成功且房间号不同' ($r.Status -eq 200 -and $code2 -and $code2 -ne $code1) "code1=$code1 code2=$code2"

# ---- 5 运营也可建房（主播=自己），观众可读详情 -------------------------------
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '运营代播间' } $Op.Token
$code3 = $r.Json.data
$createdCodes += $code3
Report '运营创建房间成功' ($r.Status -eq 200 -and $code3) "roomCode=$code3"
$d = Invoke-Case GET "$root/rooms/$code3" $null $null
Report '运营房间的 anchorId 是运营自己' ($d.Json.data.anchorId -eq $Op.UserId) "anchorId=$($d.Json.data.anchorId)"
$r = Invoke-Case GET "$root/rooms/$code1" $null $Aud.Token
Report '观众带令牌查详情同样200' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"

# ---- 6 r2 开播权限闸门：观众/隔壁商家/运营都开不了别人的房 ----------------
$r = Invoke-Case POST "$root/rooms/$code1/start" $null $Aud.Token
Report '观众开播被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Invoke-Case POST "$root/rooms/$code1/start" $null $Anchor2.Token
Report '商家B开播商家A的房间被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) msg=$($r.Json.msg)"
$r = Invoke-Case POST "$root/rooms/$code1/stop" $null $Anchor2.Token
Report '商家B下播商家A的房间被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status)"
$r = Invoke-Case POST "$root/rooms/$code1/start" $null $Op.Token
Report '运营开播他人房间被拒（特权只在下播侧）' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status)"
$r = Invoke-Case POST "$root/rooms/NOSUCHCD/start" $null $Anchor.Token
Report '开播不存在房间返回404' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 7 r2 主播自己的完整生命周期：开播 → 重复开播 → 下播 → 重复下播 → 重开 ----
$r = Invoke-Case POST "$root/rooms/$code1/start" $null $Anchor.Token
Report '主播开播成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
$d = Invoke-Case GET "$root/rooms/$code1" $null $null
Report '开播后 status=1 且 startTime 已写' ($d.Json.data.status -eq 1 -and $d.Json.data.startTime) "status=$($d.Json.data.status) startTime=$($d.Json.data.startTime)"
Report '开播写入流地址 {webrtcBaseUrl}/{roomCode}' ($d.Json.data.streamUrl -eq "http://localhost:8889/$code1") "streamUrl=$($d.Json.data.streamUrl)"
$r = Invoke-Case POST "$root/rooms/$code1/start" $null $Anchor.Token
Report '重复开播返回409' ($r.Status -eq 409 -and $r.Json.code -eq 40901) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Invoke-Case POST "$root/rooms/$code1/stop" $null $Anchor.Token
Report '主播下播成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
$d = Invoke-Case GET "$root/rooms/$code1" $null $null
Report '下播后 status=2 且 endTime 已写' ($d.Json.data.status -eq 2 -and $d.Json.data.endTime) "status=$($d.Json.data.status) endTime=$($d.Json.data.endTime)"
Report '下播清空流地址' ($null -eq $d.Json.data.streamUrl) "streamUrl=$($d.Json.data.streamUrl)"
$r = Invoke-Case POST "$root/rooms/$code1/stop" $null $Anchor.Token
Report '重复下播返回409' ($r.Status -eq 409 -and $r.Json.code -eq 40902) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Invoke-Case POST "$root/rooms/$code1/start" $null $Anchor.Token
Report '已结束房间不可重开' ($r.Status -eq 409 -and $r.Json.code -eq 40902) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 8 r2 未开播直接下播 + 运营强制下播 -------------------------------------
$r = Invoke-Case POST "$root/rooms/$code2/stop" $null $Anchor.Token
Report '未开播直接下播返回409' ($r.Status -eq 409 -and $r.Json.code -eq 40903) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Invoke-Case POST "$root/rooms/$code2/start" $null $Anchor.Token
Report '主播开播code2成功' ($r.Status -eq 200) "HTTP=$($r.Status)"
$r = Invoke-Case POST "$root/rooms/$code2/stop" $null $Op.Token
Report '运营强制下播他人房间成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
$d = Invoke-Case GET "$root/rooms/$code2" $null $null
Report '强制下播后 status=2 且流地址清空' ($d.Json.data.status -eq 2 -and $null -eq $d.Json.data.streamUrl) "status=$($d.Json.data.status) streamUrl=$($d.Json.data.streamUrl)"

# ---- 9 r3 广场分页 ----------------------------------------------------------
# 基线：此刻库内属于冒烟账号的房间恰为 code1(已结束) code2(已结束) code3(未开播)。
# 再建三个直播中的房间，改库把 online_count 造成 30/10/20（模拟 Redis 定时回写），
# 预期广场按在线人数降序：L1(30) → L3(20) → L2(10)。
$liveCodes = @()
foreach ($t in @(@('广场直播间L1', 30), @('广场直播间L2', 10), @('广场直播间L3', 20))) {
    $r = Invoke-Case POST "$root/rooms" @{ roomTitle = $t[0] } $Anchor.Token
    $c = $r.Json.data
    $createdCodes += $c; $liveCodes += $c
    Invoke-Case POST "$root/rooms/$c/start" $null $Anchor.Token | Out-Null
    Invoke-MySql "update live_room set online_count=$($t[1]) where room_code='$c'"
}
$expectOrder = @($liveCodes[0], $liveCodes[2], $liveCodes[1])   # 30 → 20 → 10

$r = Invoke-Case GET "$root/rooms?status=1&pageNum=1&pageSize=20" $null $null
$gotCodes = @($r.Json.data.list | ForEach-Object { $_.roomCode })
Report '广场只看直播中 total=3' ($r.Status -eq 200 -and $r.Json.data.total -eq 3) "total=$($r.Json.data.total)"
Report '列表按在线人数降序' (($gotCodes -join ',') -eq ($expectOrder -join ',')) "实际=$($gotCodes -join ',') 预期=$($expectOrder -join ',')"

# 房间表是全局的：其它冒烟/e2e 脚本留下的历史房间也会计入全量 total，
# 所以期望值取库内总数动态对照（只验"不传 status 不筛状态"，不依赖脏数据量）。
$allRooms = [int](Get-MySqlScalar 'select count(*) from live_room')
$r = Invoke-Case GET "$root/rooms?pageNum=1&pageSize=20" $null $null
Report "不传status查全部 total=$allRooms（与库内总数一致）" ($r.Status -eq 200 -and $r.Json.data.total -eq $allRooms) "total=$($r.Json.data.total) 库内=$allRooms"

$r = Invoke-Case GET "$root/rooms?status=1&pageNum=1&pageSize=2" $null $null
Report '分页第1页：2条且pages=2' ($r.Json.data.list.Count -eq 2 -and $r.Json.data.total -eq 3 -and $r.Json.data.pages -eq 2) "条数=$($r.Json.data.list.Count) total=$($r.Json.data.total) pages=$($r.Json.data.pages)"
$r = Invoke-Case GET "$root/rooms?status=1&pageNum=2&pageSize=2" $null $null
Report '分页第2页：剩余1条不重不漏' ($r.Json.data.list.Count -eq 1 -and $r.Json.data.list[0].roomCode -eq $expectOrder[2]) "roomCode=$($r.Json.data.list[0].roomCode) 预期=$($expectOrder[2])"

$r = Invoke-Case GET "$root/rooms?status=9" $null $null
Report '非法status=9返回400' ($r.Status -eq 400 -and $r.Json.code -eq 40000) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Invoke-Case GET "$root/rooms?pageSize=1000" $null $null
Report 'pageSize=1000返回400（DoS防线）' ($r.Status -eq 400 -and $r.Json.code -eq 40000) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 10 r4 跨域契约：往不存在的房间挂拍品必须被拦 ----------------------------
# 本库刻意不建外键，参照完整性由应用层兜底：auction 经 RoomQueryApi 问 room 域
# "这个 roomId 存在吗"。断言写在 room 的冒烟里，因为契约的实现方在这里 ——
# 实现类若没被组件扫描装配上，auction 启动就会失败，这条则验证它真的在干活。
$r = Invoke-Case POST "$root/goods" @{ roomId = 99999999; goodsName = '孤儿拍品'; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token
Report '往不存在房间挂拍品被拒' ($r.Status -eq 400 -and $r.Json.code -eq 40001) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"
# 正例：真实房间可挂。roomCode → 内部 roomId 走详情接口换取（对外契约里只有 roomCode）
$d = Invoke-Case GET "$root/rooms/$code3" $null $null
$realRoomId = $d.Json.data.roomId
$r = Invoke-Case POST "$root/goods" @{ roomId = $realRoomId; goodsName = 'r4契约正例拍品'; startPrice = 100.00; stepPrice = 10.00 } $Anchor.Token
$gR4 = $r.Json.data
Report '真实房间挂拍品成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $gR4) "roomId=$realRoomId goodsId=$gR4"
if ($gR4) { Invoke-Case DELETE "$root/goods/$gR4" $null $Anchor.Token | Out-Null }

# ---- 清理：删掉本脚本创建的房间，保证可重复执行 ------------------------------
if ($createdCodes.Count -gt 0) {
    $inList = ($createdCodes | ForEach-Object { "'$_'" }) -join ','
    Invoke-MySql "delete from live_room where room_code in ($inList)"
}

# ---- 汇总 -------------------------------------------------------------------
Write-Output ''
Write-Output "========== 直播间冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
