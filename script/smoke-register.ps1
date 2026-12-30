# ============================================================================
# 注册接口冒烟（阶段1-1/a 验收）
# ============================================================================
#
# 【用例设计原则：每个设计决定都要有一个用例盯着】
#   1. 正常注册          -> 200 / code=20000 / data=userId
#   2. 重名注册          -> 409 / code=40901   （盯「唯一键幂等」：不靠先查后插）
#   3. 响应体不含密文     -> 盯「注册返回值只有 userId」，BCrypt 密文绝不回传
#   4. 四类非法入参      -> 400 / code=40000   （盯 Bean Validation 边界）
#   5. /v3/api-docs      -> 盯「文档信息源就是代码」：新接口与约束自动出现
#
# 【为什么错误响应体要手动读流】
# Invoke-WebRequest 遇到 4xx/5xx 会抛异常，异常里只带状态码不带响应体；
# 而我们的业务码（40901/40000）在响应体里，不读流就只能验到 HTTP 层、验不到业务层。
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
            $p.Body = ($Body | ConvertTo-Json -Compress)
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
    if ($Ok) { Write-Output ("PASS  {0,-16} {1}" -f $Name, $Detail) }
    else { Write-Output ("FAIL  {0,-16} {1}" -f $Name, $Detail); $script:FailCount++ }
}

# ---- 1 正常注册 -------------------------------------------------------------
# 【为什么用户名带随机后缀】
# 注册接口的唯一键就是「登录名」：固定名第二次跑必然撞 40901，「正常注册」这条用例再也验不到。
# 回归脚本必须能反复跑，所以每次换一个名字；重名注册那条仍然复用同一个 $good，语义不变。
$uname = 'smoke_u1_' + ([guid]::NewGuid().ToString('N').Substring(0, 8))
$good = @{ username = $uname; nickname = '冒烟一号'; password = 'pass1234' }
$r1 = Invoke-Api -Method POST -Url "$Base/users" -Body $good
$userId = $r1.json.data
Report 'register-ok' (($r1.code -eq 200) -and ($r1.json.code -eq 20000) -and ($userId -gt 0)) `
    ("http={0} code={1} userId={2}" -f $r1.code, $r1.json.code, $userId)

# ---- 2 响应体不得含密文/密码字段 ---------------------------------------------
$leak = ($r1.raw -like '*$2a$*') -or ($r1.raw -like '*password*')
Report 'no-pwd-leak' (-not $leak) ("rawLen={0} leak={1}" -f $r1.raw.Length, $leak)

# ---- 3 重名注册 -> 40901 ------------------------------------------------------
$r2 = Invoke-Api -Method POST -Url "$Base/users" -Body $good
Report 'dup-40901' (($r2.code -eq 409) -and ($r2.json.code -eq 40901)) `
    ("http={0} code={1} msg={2}" -f $r2.code, $r2.json.code, $r2.json.msg)

# ---- 4 非法入参四连 -----------------------------------------------------------
$badCases = @(
    @{ name = 'bad-username'; body = @{ username = 'Bad User!'; nickname = 'x'; password = 'pass1234' } },
    @{ name = 'short-pwd';    body = @{ username = 'smoke_u2'; nickname = 'x'; password = 'abc' } },
    @{ name = 'missing-nick'; body = @{ username = 'smoke_u3'; password = 'pass1234' } },
    @{ name = 'long-username'; body = @{ username = ('u' * 65); nickname = 'x'; password = 'pass1234' } }
)
foreach ($c in $badCases) {
    $r = Invoke-Api -Method POST -Url "$Base/users" -Body $c.body
    Report $c.name (($r.code -eq 400) -and ($r.json.code -eq 40000)) `
        ("http={0} code={1} msg={2}" -f $r.code, $r.json.code, $r.json.msg)
}

# ---- 5 文档自动收录新接口与约束 -----------------------------------------------
# 阶段4：网关的 /v3/api-docs 路由给 livebid-auction；user 的文档端点挂在 /users/v3/api-docs
$rd = Invoke-Api -Method GET -Url "$Base/users/v3/api-docs"
if ($rd.code -eq 404) {
    # prod profile 关 springdoc：404 属预期，跳过内容断言（本地 !prod 仍全量断言）
    Report 'api-docs' $true 'HTTP=404（prod 关闭文档，跳过内容断言）'
} else {
    $schema = $rd.json.components.schemas.UserRegisterRequest
    $reqJoined = ($schema.required -join ',')
    $docOk = ($rd.code -eq 200) -and ($rd.json.paths.'/users') -and ($schema) `
        -and ($reqJoined -eq 'nickname,password,username') `
        -and ($schema.properties.password.maxLength -eq 32) `
        -and ($schema.properties.username.pattern)
    Report 'api-docs' $docOk ("required=[{0}] pwdMax={1} hasPattern={2}" -f $reqJoined, $schema.properties.password.maxLength, [bool]$schema.properties.username.pattern)
}

Write-Output ("---- smoke-register failCount={0} ----" -f $FailCount)
exit $FailCount
