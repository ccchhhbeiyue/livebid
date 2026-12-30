# ============================================================================
# 登录接口冒烟（阶段1-1/b 验收）
# ============================================================================
#
# 【用例与设计决定一一对应】
#   登录签发   -> token 三段、alg=HS256、sub/role/iss/exp-iat 全部核对
#   响应无密文 -> BCrypt 密文绝不回传
#   错密码     -> 401 / 40101
#   用户不存在 -> 401 / 40101，且 msg 与错密码**逐字相同**（防用户名枚举）
#   耗时参考   -> 错密码 vs 不存在 两条路径耗时同量级（时序对齐，只观测不断言）
#   空密码     -> 400 / 40000
#   文档收录   -> /users/login 自动进 OpenAPI
#
# 【为什么解 token 要在脚本里做】
# 签发是否正确不能只看"返回了一串字符"：base64url 解开后
# header 的 alg、payload 的每个 claim 才是契约本体。
# 这一步等价于替 1-1/c 的验签做了一半的预演。
# ============================================================================

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$Base = 'http://localhost:8080'
$FailCount = 0

function Invoke-Api {
    param([string]$Method, [string]$Url, [object]$Body)
    try {
        $p = @{ Method = $Method; Uri = $Url; UseBasicParsing = $true; TimeoutSec = 15 }
        if ($Body) {
            $p.Body = ([Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Compress)))
            $p.ContentType = 'application/json;charset=UTF-8'
        }
        $r = Invoke-WebRequest @p
        $raw = [Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())
        return @{ code = $r.StatusCode; raw = $raw; json = ($raw | ConvertFrom-Json) }
    } catch {
        $resp = $_.Exception.Response
        if (-not $resp) { throw }
        $sr = New-Object IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
        $raw = $sr.ReadToEnd()
        return @{ code = $resp.StatusCode.value__; raw = $raw; json = ($raw | ConvertFrom-Json) }
    }
}

function Report {
    param([string]$Name, [bool]$Ok, [string]$Detail)
    if ($Ok) { Write-Output ("通过  {0,-12} {1}" -f $Name, $Detail) }
    else { Write-Output ("失败  {0,-12} {1}" -f $Name, $Detail); $script:FailCount++ }
}

function B64Url-Decode {
    param([string]$s)
    $b = $s.Replace('-', '+').Replace('_', '/')
    # 补垫规则：base64 去掉垫符后长度除 4 余 2 → 补两个 '='，余 3 → 补一个。
    # （第一版写反了，FromBase64String 直接报「长度无效」—— 验证工具自己的 bug。）
    switch ($b.Length % 4) {
        2 { $b += '==' }
        3 { $b += '=' }
    }
    return [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($b))
}

# ---- 1 注册临时账号 -----------------------------------------------------------
# 【为什么用户名带随机后缀】
# 固定名第二次跑必然撞唯一键（40901），「临时注册」与依赖它的 sub 断言就全废了。
# 回归脚本必须能反复跑，所以每次换一个名字。
$uname = 'smoke_l1_' + ([guid]::NewGuid().ToString('N').Substring(0, 8))
$r0 = Invoke-Api -Method POST -Url "$Base/users" -Body @{ username = $uname; nickname = '冒烟登录'; password = 'pass1234' }
$userId = $r0.json.data
Report '临时注册' (($r0.code -eq 200) -and ($userId -gt 0)) ("userId={0}" -f $userId)

# ---- 2 登录签发：解开 token 逐 claim 核对 --------------------------------------
# 注：不断言 header.typ —— jjwt 0.12+ 默认不写 typ（RFC 7519 里它是可选字段，
# Bearer 语境下类型自明），实测头部原文就是 {"alg":"HS256"}。
$r1 = Invoke-Api -Method POST -Url "$Base/users/login" -Body @{ username = $uname; password = 'pass1234' }
$d = $r1.json.data
$parts = $d.accessToken.Split('.')
$header = (B64Url-Decode $parts[0]) | ConvertFrom-Json
$payload = (B64Url-Decode $parts[1]) | ConvertFrom-Json
$ttlOk = ($payload.exp - $payload.iat) -eq 7200
$ok = ($r1.code -eq 200) -and ($r1.json.code -eq 20000) -and ($parts.Count -eq 3) `
    -and ($header.alg -eq 'HS256') `
    -and ($payload.sub -eq "$userId") -and ($payload.role -eq 0) -and ($payload.iss -eq 'livebid') `
    -and $ttlOk -and ($d.tokenType -eq 'Bearer') -and ($d.expiresInSeconds -eq 7200) -and ($d.nickname -eq '冒烟登录')
Report '登录签发' $ok ("alg={0} sub={1} role={2} iss={3} exp-iat={4} 段数={5}" -f $header.alg, $payload.sub, $payload.role, $payload.iss, ($payload.exp - $payload.iat), $parts.Count)

# ---- 3 响应体不得含 BCrypt 密文 -------------------------------------------------
Report '响应无密文' (-not ($r1.raw -like '*$2a$*')) ("rawLen={0}" -f $r1.raw.Length)

# ---- 4 错密码 -> 40101 ----------------------------------------------------------
$r2 = Invoke-Api -Method POST -Url "$Base/users/login" -Body @{ username = $uname; password = 'wrongpass1' }
Report '错密码40101' (($r2.code -eq 401) -and ($r2.json.code -eq 40101)) ("msg={0}" -f $r2.json.msg)

# ---- 5 用户不存在 -> 同码同消息 --------------------------------------------------
$r3 = Invoke-Api -Method POST -Url "$Base/users/login" -Body @{ username = 'no_such_user_x'; password = 'pass1234' }
Report '不存在40101' (($r3.code -eq 401) -and ($r3.json.code -eq 40101)) ("msg={0}" -f $r3.json.msg)
Report '防枚举同消息' ($r2.json.msg -eq $r3.json.msg) ("两条msg逐字相同={0}" -f ($r2.json.msg -eq $r3.json.msg))

# ---- 6 时序对齐参考值（只观测不断言：单机抖动大，断言会制造假失败）---------------
$t1 = Measure-Command { Invoke-Api -Method POST -Url "$Base/users/login" -Body @{ username = $uname; password = 'wrongpass1' } | Out-Null }
$t2 = Measure-Command { Invoke-Api -Method POST -Url "$Base/users/login" -Body @{ username = 'no_such_user_x'; password = 'pass1234' } | Out-Null }
Write-Output ("参考  错密码耗时={0:N0}ms  不存在耗时={1:N0}ms（同量级即对齐）" -f $t1.TotalMilliseconds, $t2.TotalMilliseconds)

# ---- 7 空密码 -> 400 -------------------------------------------------------------
$r4 = Invoke-Api -Method POST -Url "$Base/users/login" -Body @{ username = $uname; password = '' }
Report '空密码400' (($r4.code -eq 400) -and ($r4.json.code -eq 40000)) ("msg={0}" -f $r4.json.msg)

# ---- 8 文档自动收录 ---------------------------------------------------------------
# 阶段4：网关的 /v3/api-docs 路由给 livebid-auction；user 的文档端点挂在 /users/v3/api-docs
$rd = Invoke-Api -Method GET -Url "$Base/users/v3/api-docs"
if ($rd.code -eq 404) {
    # 阶段5-4：compose 交付形态（prod）关 springdoc，404 属预期
    Report '文档收录' $true 'HTTP=404（prod 关闭文档，跳过内容断言）'
} else {
    Report '文档收录' ([bool]$rd.json.paths.'/users/login') ("paths含/users/login={0}" -f ([bool]$rd.json.paths.'/users/login'))
}

Write-Output ("---- 登录冒烟 失败数={0} ----" -f $FailCount)
exit $FailCount
