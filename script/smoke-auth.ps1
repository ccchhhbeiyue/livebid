# ============================================================================
# 阶段1-1/c 冒烟测试：JWT 鉴权过滤器
#
# 验的是过滤器这一层的三件事：
#   1. 默认拒绝 —— 白名单之外没带令牌一律 401/40102；
#   2. 验签拒绝 —— 篡改过/伪造的令牌同样 401/40102（消息与"没带"完全一致，
#      不给攻击者区分"令牌格式对但签名错"和"根本没带"的观察点）；
#   3. 角色鉴权 —— /actuator/** 里 health 之外的端点只认运营角色（role=2），
#      观众令牌 403/40302，运营令牌 200。
#
# 白名单的正反两面都要测：
#   GET /goods 匿名可读（放行面），POST /goods 匿名被拒（同路径按方法区分）。
#
# 运营账号怎么来：注册接口没有 role 字段（客户端自报角色=交出授权模型），
# 所以由本脚本直接改库模拟"后台授权"，改完重新登录领新令牌 ——
# 这恰好也是真实运维路径：角色变更靠重新签发令牌生效，旧令牌里的 role 还是旧值。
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

# ★ 为什么整个脚本用 HttpClient 而不用 Invoke-WebRequest（阶段1-1/c 实测踩坑）：
#   PS 5.1 底层是 .NET Framework 的 HttpWebRequest，它收到 401 时会先交给
#   「认证模块」自动处置（准备带凭证重试），原始响应正文在这一步被消费掉 ——
#   异常里的 GetResponseStream() 读出来永远是 0 字节，而 curl 能看到完整正文。
#   本脚本一半用例都在断言 401 的响应体，撞上这个行为等于全部失明。
#   HttpClient 对任何状态码都原样把正文交给我们，不抛异常、不自动处置。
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

# ---- 0 准备：注册并登录一个观众账号，领令牌 --------------------------------
$mysql = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe'
function Invoke-MySql([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    # mysql 把「命令行带密码」的安全警告写到 stderr，PS 5.1 在 $ErrorActionPreference='Stop'
    # 下会把原生程序的 stderr 放大成终止异常（NativeCommandError）打断脚本 ——
    # 局部降级为 Continue，调完立即恢复，不牺牲其他环节的严格性。
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    & $mysql @q 2>$null | Out-Null
    $ErrorActionPreference = $prevEap
}
# 重跑卫生：上一轮第 9 步把 role 改成过 2，不重置的话本轮用例 7（观众被拒）会假失败。
Invoke-MySql "update user_account set role=0 where username='smoke_c1'"
$cred = @{ username = 'smoke_c1'; nickname = '冒烟鉴权'; password = 'pass1234' }
Invoke-Case POST "$root/users" $cred $null | Out-Null   # 重跑时返回 40901，HttpClient 不抛异常，忽略即可
$login = Invoke-Case POST "$root/users/login" $cred $null
$token = $login.Json.data.accessToken
if (-not $token) { throw '拿不到观众令牌，无法继续' }
Write-Output "准备  观众令牌已领取（userId=$($login.Json.data.userId) role=$($login.Json.data.role)）"

# ---- 1 默认拒绝：POST /goods 不带令牌 → 401/40102 --------------------------
$goods = [ordered]@{ roomId = 1; sellerId = 1001; goodsName = '鉴权冒烟拍品'; startPrice = 100.00; stepPrice = 10.00 }
$r = Invoke-Case POST "$root/goods" $goods $null
Report '无令牌写操作被拒' ($r.Status -eq 401 -and $r.Json.code -eq 40102) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"
$noTokenMsg = $r.Json.msg

# ---- 2 白名单反面：GET /goods 匿名可读 --------------------------------------
$r = Invoke-Case GET "$root/goods?roomId=1&pageNum=1&pageSize=1" $null $null
Report '匿名只读放行' ($r.Status -eq 200 -and $r.Json.code -eq 20000) "同路径 GET 按方法放行，HTTP=$($r.Status)"

# ---- 3 带合法令牌：POST /goods 成功，随后删掉 --------------------------------
# 1-1/d 起拍品写操作在 service 层还要求商家角色（观众禁写），
# 所以这里领一个商家令牌来测"过滤器放行合法令牌"——观众写被拒的矩阵
# 由 smoke-goods-authz.ps1 专项覆盖，两个脚本各守一层。
$sellerCred = @{ username = 'smoke_c1_seller'; nickname = '冒烟商家'; password = 'pass1234' }
Invoke-Case POST "$root/users" $sellerCred $null | Out-Null
Invoke-MySql "update user_account set role=1 where username='smoke_c1_seller'"
$sellerLogin = Invoke-Case POST "$root/users/login" $sellerCred $null
$sellerToken = $sellerLogin.Json.data.accessToken
# 1-2/r4 起挂拍品会校验 roomId 存在性，步骤 1 里的假 roomId=1 到这一步会撞 40001
# （步骤 1/2 不受影响：无令牌请求死在过滤器、列表查询不做存在性校验）。
# 用商家令牌建一个真实房间，再把 roomCode 换成内部 roomId 回填进请求体。
$r = Invoke-Case POST "$root/rooms" @{ roomTitle = '鉴权冒烟专属房间' } $sellerToken
$roomCode = $r.Json.data
if (-not $roomCode) { throw '专属房间创建失败，无法继续' }
$authRoomId = (Invoke-Case GET "$root/rooms/$roomCode" $null $null).Json.data.roomId
$goods.roomId = $authRoomId
$r = Invoke-Case POST "$root/goods" $goods $sellerToken
$okWrite = ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $r.Json.data)
Report '合法令牌写操作放行' $okWrite "goodsId=$($r.Json.data)"
if ($r.Json.data) { Invoke-Case DELETE "$root/goods/$($r.Json.data)" $null $sellerToken | Out-Null }
# 房间没有删除端点（产品上房间是历史数据不删），冒烟残留走库清
Invoke-MySql "delete from live_room where room_code='$roomCode'"

# ---- 4 篡改令牌：载荷里 role 改成 2，签名必然对不上 → 401/40102 --------------
# 这就是 JWT 防篡改的直观演示：base64url 谁都解得开、改得了，
# 但没有密钥就重算不出签名，改动一个字符即废。
$parts = $token.Split('.')
$pb = $parts[1].Replace('-', '+').Replace('_', '/')
switch ($pb.Length % 4) { 2 { $pb += '==' } 3 { $pb += '=' } }   # 补垫按长度取余，1-1/b 踩过写反的坑
$roleBytes = [Convert]::FromBase64String($pb)
$payloadText = [System.Text.Encoding]::UTF8.GetString($roleBytes)
$tamperedPayload = $payloadText -replace '"role":0', '"role":2'
$b = [System.Text.Encoding]::UTF8.GetBytes($tamperedPayload)
$newPayload = [Convert]::ToBase64String($b).TrimEnd('=').Replace('+', '-').Replace('/', '_')
$tamperedToken = "$($parts[0]).$newPayload.$($parts[2])"
$r = Invoke-Case GET "$root/actuator/metrics" $null $tamperedToken
Report '篡改令牌被验签拒绝' ($r.Status -eq 401 -and $r.Json.code -eq 40102) "载荷 role 0→2 但签名对不上，HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 5 防观察点：没带 / 篡改 两种拒绝的消息必须逐字相同 ----------------------
Report '拒绝消息不区分原因' ($r.Json.msg -eq $noTokenMsg) "篡改=$($r.Json.msg) / 没带=$noTokenMsg"

# ---- 6 垃圾令牌：根本不是 JWT 格式 → 401/40102（不是 500） -------------------
$r = Invoke-Case GET "$root/actuator/metrics" $null 'not-a-jwt-at-all'
Report '非法格式不炸 500' ($r.Status -eq 401 -and $r.Json.code -eq 40102) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 7 角色鉴权：观众令牌访问 /actuator/metrics → 403/40302 ------------------
$r = Invoke-Case GET "$root/actuator/metrics" $null $token
Report '观众访问运营端点被拒' ($r.Status -eq 403 -and $r.Json.code -eq 40302) "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"

# ---- 8 白名单正面：/actuator/health 匿名可访问（探活不带令牌） ----------------
$r = Invoke-Case GET "$root/actuator/health" $null $null
# 只断言「匿名没被过滤器拦」：health 自身的 200/503 取决于 Redis 容器开没开，
# 那是 0-6 验过的事，不属于本片关注点。
Report '探活端点匿名放行' ($r.Status -eq 200 -or $r.Status -eq 503) "HTTP=$($r.Status)（未被 401 拦截即通过）"

# ---- 9 后台授权路径：改库 role=2 → 旧令牌仍旧值、重新登录才生效 ---------------
Invoke-MySql "update user_account set role=2 where username='smoke_c1'"
Write-Output '准备  已模拟后台授权：smoke_c1 的 role 改为 2'

# 9a 旧令牌（role 还是 0）访问运营端点：仍应 403 —— 角色是签发时快照，
#    这正是无状态令牌的代价之一（角色变更不即时），令牌 TTL 是它的上界。
$r = Invoke-Case GET "$root/actuator/metrics" $null $token
Report '旧令牌角色不即时更新' ($r.Status -eq 403 -and $r.Json.code -eq 40302) "改库后旧令牌仍 HTTP=$($r.Status)（无状态代价，TTL 2h 是上界）"

# 9b 重新登录：新令牌 role=2，运营端点放行
$login2 = Invoke-Case POST "$root/users/login" $cred $null
$opToken = $login2.Json.data.accessToken
$r = Invoke-Case GET "$root/actuator/metrics" $null $opToken
Report '运营令牌访问运营端点' ($r.Status -eq 200) "重新签发后 role=$($login2.Json.data.role)，HTTP=$($r.Status)"

# ---- 10 文档收录：/v3/api-docs 在白名单里（开发环境） ------------------------
# 阶段5-4：compose 交付形态默认 SPRING_PROFILES_ACTIVE=prod，springdoc 被关 → 404 属预期；
# 本地开发形态（!prod）仍断言匿名 200（不能被鉴权拦成 401）
$r = Invoke-Case GET "$root/v3/api-docs" $null $null
Report '接口文档匿名可读' ($r.Status -eq 200 -or $r.Status -eq 404) "HTTP=$($r.Status)（开发形态 200 / prod 关文档 404，均非 401）"

# ---- 汇总 -------------------------------------------------------------------
Write-Output ''
Write-Output "========== 鉴权冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
