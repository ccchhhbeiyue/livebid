# ============================================================================
# 阶段1-1/d 冒烟测试：拍品写操作的归属与角色鉴权（IDOR 修复回归）
#
# 验的是权限矩阵的每一格：
#   观众(role0)  增删改一律 403/40300；
#   商家(role1)  增删改只认自己，碰别人的 403/40300；
#   运营(role2)  可下架任何拍品（删除侧 200），但改别人内容仍 403/40300。
# 外加一条 IDOR 核心断言：sellerId 取自令牌而非请求体 ——
#   body 里塞别人的 sellerId 必须被忽略，落库的 sellerId 等于令牌里的 userId。
#
# 为什么用 HttpClient 而非 Invoke-WebRequest：与 smoke-auth.ps1 同因 ——
#   PS 5.1 底层 HttpWebRequest 收到 401 会把正文交给认证模块消费掉（读出 0 字节）。
#   本脚本虽以 403 为主（403 不受此坑影响），但统一用 HttpClient 对任何状态码
#   都原样交出正文，成功/失败一个函数处理，多令牌切换也干净。
#
# 角色怎么来：注册接口没有 role 字段（客户端自报角色=交出授权模型），
#   由脚本直接改库模拟"后台授权"，改完重新登录领新令牌（角色是签发时快照）。
# ============================================================================

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$root = 'http://localhost:8080'
$room = 0   # 专属房间的内部 ID，准备段建真实房间后回填（1-2/r4 起 roomId 存在性会校验，假 ID 会全部撞墙）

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

# 注册（重跑返回 40901，忽略）→ 改库授权 → 登录领令牌。返回 token/userId/role。
function New-Account([string]$username, [int]$role) {
    $cred = @{ username = $username; nickname = $username; password = 'pass1234' }
    Invoke-Case POST "$root/users" $cred $null | Out-Null
    Invoke-MySql "update user_account set role=$role where username='$username'"
    $login = Invoke-Case POST "$root/users/login" $cred $null
    if (-not $login.Json.data.accessToken) { throw "账号 $username 登录失败，无法继续" }
    if ($login.Json.data.role -ne $role) { throw "账号 $username 应为 role=$role，实际 $($login.Json.data.role)" }
    return [pscustomobject]@{ Token = $login.Json.data.accessToken; UserId = $login.Json.data.userId }
}

function New-GoodsBody([string]$name) {
    return [ordered]@{ roomId = $room; goodsName = $name; startPrice = 100.00; stepPrice = 10.00; durationSeconds = 60 }
}

# ---- 准备：四个账号 ---------------------------------------------------------
$A   = New-Account 'smoke_seller_a' 1   # 商家 A（拍品主人）
$B   = New-Account 'smoke_seller_b' 1   # 商家 B（隔壁商家）
$Op  = New-Account 'smoke_op'        2   # 运营（平台审核）
$Aud = New-Account 'smoke_aud'       0   # 观众
Write-Output "准备  商家A userId=$($A.UserId) / 商家B userId=$($B.UserId) / 运营 userId=$($Op.UserId) / 观众 userId=$($Aud.UserId)"

# 专属房间：1-2/r4 起 add/update 都会经 RoomQueryApi 校验 roomId 存在性，
# 原先的假 ID 9100 会让所有挂拍品用例先撞 40001。由商家A建一个真实房间，
# 再用详情接口把对外 roomCode 换成内部 roomId（拍品契约里用的是内部 ID）。
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '越权冒烟专属房间' } $A.Token
$roomCode = $r.Json.data
if (-not $roomCode) { throw '专属房间创建失败，无法继续' }
$d = Invoke-Case GET "$root/rooms/$roomCode" $null $null
$room = $d.Json.data.roomId
Write-Output "准备  专属房间 roomCode=$roomCode roomId=$room"

# ---- 1 IDOR 核心：sellerId 取自令牌，body 里塞别人的 ID 必须被忽略 ------------
$body = New-GoodsBody '越权冒烟-A1'
$body.sellerId = 999999   # 故意注入一个不属于自己的卖家 ID
$r = Invoke-Case POST "$root/goods" $body $A.Token
$g1 = $r.Json.data
Report '商家A新增拍品成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $g1) "goodsId=$g1"
if (-not $g1) { throw '新增未返回 goodsId，后续用例无法继续' }
$d = Invoke-Case GET "$root/goods/$g1" $null $null
Report 'sellerId 取自令牌而非请求体' ($d.Json.data.sellerId -eq $A.UserId) "body 塞 999999，落库 sellerId=$($d.Json.data.sellerId)，令牌 userId=$($A.UserId)"
$ver = $d.Json.data.version
$put = [ordered]@{ roomId = $room; goodsName = '改过的标题'; startPrice = 100.00; stepPrice = 10.00; durationSeconds = 60; version = $ver }

# ---- 2 观众禁写：增删改一律 403/40300 ---------------------------------------
$r = Invoke-Case POST "$root/goods" (New-GoodsBody '观众试图新增') $Aud.Token
Report '观众新增被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Invoke-Case PUT "$root/goods/$g1" $put $Aud.Token
Report '观众修改被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"
$r = Invoke-Case DELETE "$root/goods/$g1" $null $Aud.Token
Report '观众删除被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 3 商家碰别人的：改 / 删都 403/40300 ------------------------------------
$r = Invoke-Case PUT "$root/goods/$g1" $put $B.Token
Report '商家B修改商家A的拍品被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"
$r = Invoke-Case DELETE "$root/goods/$g1" $null $B.Token
Report '商家B删除商家A的拍品被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 4 运营改别人内容：仍 403（运营特权只在删除侧）--------------------------
$r = Invoke-Case PUT "$root/goods/$g1" $put $Op.Token
Report '运营修改他人拍品被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40300) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 5 商家改自己：成功，version 递增 ---------------------------------------
$r = Invoke-Case PUT "$root/goods/$g1" $put $A.Token
Report '商家A修改自己的拍品成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
$d2 = Invoke-Case GET "$root/goods/$g1" $null $null
Report '修改后 version 递增' ($d2.Json.data.version -eq $ver + 1) "version $($d2.Json.data.version)（原 $ver）"

# ---- 6 运营下架别人：成功（删除侧特权）--------------------------------------
$r = Invoke-Case DELETE "$root/goods/$g1" $null $Op.Token
Report '运营下架他人拍品成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "HTTP=$($r.Status)"
$d3 = Invoke-Case GET "$root/goods/$g1" $null $null
Report '下架后拍品已不存在' ($d3.Status -eq 404 -and $d3.Json.code -eq 40401) "HTTP=$($d3.Status) code=$($d3.Json.code)"

# ---- 7 商家删自己：成功 ------------------------------------------------------
$r = Invoke-Case POST "$root/goods" (New-GoodsBody '越权冒烟-A2') $A.Token
$g2 = $r.Json.data
$r = Invoke-Case DELETE "$root/goods/$g2" $null $A.Token
Report '商家A删除自己的拍品成功' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "goodsId=$g2 HTTP=$($r.Status)"

# ---- 8 运营删不存在：404/40401（不是 500，也不是静默成功）--------------------
$r = Invoke-Case DELETE "$root/goods/99999999" $null $Op.Token
Report '运营删除不存在拍品返回404' ($r.Status -eq 404 -and $r.Json.code -eq 40401) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 9 roomId 存在性（1-2/r4）：孤儿拍品被 40001 拦住 ------------------------
# 本库刻意不建外键，参照完整性由应用层兜底。用 40001 而非 404：
# 本质是"你提交的参数引用了不存在的东西"，与"一口价低于起拍价"同一类参数错。
$bad = New-GoodsBody '孤儿拍品'
$bad.roomId = 99999999
$r = Invoke-Case POST "$root/goods" $bad $A.Token
Report 'roomId不存在被拒' ($r.Status -eq 400 -and $r.Json.code -eq 40001) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"

# ---- 清理：把本房间残留样本删干净（运营令牌可删任何），保证可重复执行 ----------
$list = Invoke-Case GET "$root/goods?roomId=$room&pageNum=1&pageSize=100" $null $null
foreach ($it in $list.Json.data.list) { Invoke-Case DELETE "$root/goods/$($it.goodsId)" $null $Op.Token | Out-Null }
# 房间本体也清掉：房间 API 没有删除端点（已结束的房间是历史数据，产品上不删），
# 冒烟残留只能走库清 —— 不清的话每跑一次就多一个房间，污染广场分页的 total
Invoke-MySql "delete from live_room where room_code='$roomCode'"

# ---- 汇总 -------------------------------------------------------------------
Write-Output ''
Write-Output "========== 拍品越权冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0