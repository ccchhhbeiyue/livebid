# ============================================================================
# 阶段0-2 冒烟测试：拍品 CRUD 五个接口
#
# 为什么写成脚本而不是手敲 curl：
#   每次改完 controller/service/全局异常处理都要重跑同一组用例。
#   没有脚本就没有"退化"的概念 —— 改坏了自己不知道，是最贵的一类返工。
#   阶段1-3 出价核心会在这个基础上继续加用例（并发出价、幂等重放、越权）。
#
# 为什么用 UTF8.GetBytes 而不是直接把字符串交给 -Body：
#   Windows PowerShell 5.1 对 -Body 里的字符串会按它自己的默认编码处理，
#   中文和 emoji 会先被毁一次，到服务端已经是乱码 ——
#   于是这个脚本"测过了"但 utf8mb4 到底生没生效完全没验到。
#   显式转成 UTF-8 字节数组，编码链路才全程由我们控制。
#   （这也是实战通用技巧：测字符集问题，必须自己控制请求体的字节序列。）
#
# 同样地，响应方向也不能信 Invoke-RestMethod 的默认解码，见 Invoke-Api 里的注释。
#   本轮真实踩过：库里字节完全正确，脚本却报 utf8mb4 失败 —— 因为 5.1 把响应按
#   ISO-8859-1 解了。结论：**验证工具也是被测系统的一部分**，
#   看到失败先分清"真失败"还是"观测失真"（判别手段：看字节，别看渲染）。
# ============================================================================

$ErrorActionPreference = 'Stop'
# Invoke-WebRequest 默认会把进度条写到信息流里，把脚本输出搅成一团。
# 排障时看不清输出的代价远高于看不到进度，所以关掉。
$ProgressPreference = 'SilentlyContinue'
$base = 'http://localhost:8080/goods'

# PS 5.1 下控制台默认代码页是 936(GBK)，直接打印 UTF-8 字节会显示成乱码。
# 注意：这只影响"我看得到吗"，不影响数据本身 —— 上一轮就是卡在这里误判过。
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

function Invoke-Api {
    param([string]$Method, [string]$Uri, $BodyObj)

    # 【为什么不用 Invoke-RestMethod 直接拿结果】
    # Windows PowerShell 5.1 在响应 Content-Type 为 application/json 且不带 charset 时，
    # 会按 ISO-8859-1 而不是 UTF-8 解码响应体（JSON 规范其实默认就是 UTF-8）。
    # 于是服务端的中文/emoji 会在客户端被毁一次 —— 测试报"utf8mb4 失败"，
    # 而库里的字节完全正确，完全是假警报。
    # 解法：从 RawContentStream 拿原始字节，自己按 UTF-8 解码。
    # 这类“观测手段本身不可靠”的问题，思路都是同一个：把解码环节控在自己手里，
    # 而不是全交给工具的默认行为。
    $params = @{ Method = $Method; Uri = $Uri; UseBasicParsing = $true }
    if ($null -ne $BodyObj) {
        $json = $BodyObj | ConvertTo-Json -Depth 5
        $params.ContentType = 'application/json; charset=utf-8'
        # 请求体方向也一样：显式转 UTF-8 字节，编码链路全程由我们控制
        $params.Body = [System.Text.Encoding]::UTF8.GetBytes($json)
    }
    $resp = Invoke-WebRequest @params
    $text = [System.Text.Encoding]::UTF8.GetString($resp.RawContentStream.ToArray())
    return $text | ConvertFrom-Json
}

# ----------------------------------------------------------------------------
# 阶段0-4 新增：负例断言从"失败了"升级为"因为正确的原因被正确地拒绝"。
#
# 为什么这个升级是必要的：
#   "请求抛异常了"这个断言太弱 —— 服务端自己崩了（500 + 堆栈页）也算通过。
#   阶段0-4 之前本脚本的四个负例就是这么"通过"的，而实际返回的是 500。
#   断言到 HTTP 状态 + 5 位业务码，才能区分"校验生效"和"程序炸了"。
#
# 为什么要自己从异常里挖响应体：
#   Invoke-WebRequest 在 4xx/5xx 时抛 WebException，响应体默认被丢掉。
#   但统一响应体的价值恰恰在错误时体现，所以必须从 ex.Response 的流里读回来。
#   仍然显式用 UTF-8 解码，理由同 Invoke-Api。
# ----------------------------------------------------------------------------
function Invoke-ApiFail {
    param([string]$Method, [string]$Uri, $BodyObj)

    $params = @{ Method = $Method; Uri = $Uri; UseBasicParsing = $true }
    if ($null -ne $BodyObj) {
        $json = $BodyObj | ConvertTo-Json -Depth 5
        $params.ContentType = 'application/json; charset=utf-8'
        $params.Body = [System.Text.Encoding]::UTF8.GetBytes($json)
    }

    try {
        Invoke-WebRequest @params | Out-Null
    } catch [System.Net.WebException] {
        $resp = $_.Exception.Response
        if ($null -eq $resp) { throw }
        $reader = New-Object System.IO.StreamReader($resp.GetResponseStream(), [System.Text.Encoding]::UTF8)
        $text = $reader.ReadToEnd()
        $reader.Close()
        $body = $text | ConvertFrom-Json
        return [pscustomobject]@{
            Status = [int]$resp.StatusCode
            Code   = $body.code
            Msg    = $body.msg
        }
    }
    # 走到这里说明请求居然成功了 —— 这本身就是断言失败。
    # 用 throw 而不是 return $null：在 $ErrorActionPreference='Stop' 下立即中止，
    # 而不是带着一个空结果继续跑、最后报一个看不懂的错。
    throw "预期失败，但请求成功了：$Method $Uri"
}

function Assert-Reject {
    param([string]$Title, [int]$Status, [int]$Code, $Actual)

    if ($Actual.Status -ne $Status -or $Actual.Code -ne $Code) {
        throw "$Title → 期望 HTTP $Status / code $Code，实际 HTTP $($Actual.Status) / code $($Actual.Code) / msg '$($Actual.Msg)'"
    }
    Write-Output "OK  $Title → HTTP $($Actual.Status) code $($Actual.Code) msg=$($Actual.Msg)"
}

function Show($title, $obj) {
    Write-Output "---------- $title ----------"
    $obj | ConvertTo-Json -Depth 5 -Compress
    Write-Output ''
}

# ========== 1. 新增（含中文 + emoji，验 utf8mb4）==========
$new = [ordered]@{
    roomId          = 1
    sellerId        = 1001
    goodsName       = '和田玉手串 🎋 编号A-07'
    goodsImg        = 'https://img.example.com/a07.jpg'
    detail          = '<p>创建时就带上图文详情</p>'
    startPrice      = 199.00
    stepPrice       = 50.00
    fixedPrice      = 2000.00
    durationSeconds = 300
}
$r = Invoke-Api POST $base $new
Show 'POST /goods  新增拍品' $r
$goodsId = $r.data
if (-not $goodsId) { throw '新增未返回 goodsId，useGeneratedKeys 回填失败' }

# ========== 2. 查详情（验主键回填的 ID 真的可用 + 服务端建立的不变量）==========
$r = Invoke-Api GET "$base/$goodsId"
Show 'GET /goods/{id}  详情' $r
if ($r.data.status -ne 0) { throw "不变量被破坏：新建拍品 status 应为 0，实际 $($r.data.status)" }
if ($r.data.currentPrice -ne $r.data.startPrice) { throw "不变量被破坏：currentPrice 应等于 startPrice" }
if ($r.data.goodsName -notlike '*🎋*') { throw 'utf8mb4 验证失败：emoji 没能原样读回（4 字节字符被截断或替换）' }
# 【本轮新修的一个静默丢数据 bug】insert 语句原本不列 detail，
# 理由是"详情走后续独立接口"，但那个接口从未存在。
# 于是 POST 传了 detail、返回 200、库里却是 NULL —— 没有任何报错，只有数据不见了。
# 这条断言把契约与持久化钉在一起：请求体里有的字段，就必须真存进去。
if ($r.data.detail -ne '<p>创建时就带上图文详情</p>') { throw "POST 传入的 detail 没有落库（insert 漏列），实际=$($r.data.detail)" }
Write-Output 'OK  POST 传入的 detail 已落库，能从详情接口原样读回'

# ========== 2b. DTO 防线：客户端试图注入只属于服务端的字段 ==========
# 旧实现直接拿实体当请求体，下面这四个字段会被原样写进库：
#   status=3 能造出一个"已成交但没有任何订单"的拍品，后续落锤与结算都会被它绊倒；
#   currentPrice=0.01 能把当前价直接改掉；goodsId 能指定主键。
# 当时靠 service 里逐个 setXxx(null) 覆盖来防守 —— 靠纪律，而纪律会被遗忘。
# 现在 AuctionGoodsSaveRequest 里根本没有这些字段，Jackson 直接忽略，防守变成结构性的。
#
# 注意本用例断言的是"请求成功但注入无效"，不是"请求被拒绝"。
# 这是两种完全不同的安全模型：拒绝会让合法的多余字段也报错（对前端不友好），
# 忽略则让攻击面在类型层面直接消失。
$hostile = [ordered]@{
    roomId          = 1
    sellerId        = 1001
    goodsName       = '注入探测用拍品'
    startPrice      = 100.00
    stepPrice       = 10.00
    durationSeconds = 60
    status          = 3
    currentPrice    = 0.01
    bidCount        = 999
    goodsId         = 999999
}
$r = Invoke-Api POST $base $hostile
$probeId = $r.data
if (-not $probeId) { throw '注入探测用例未能创建拍品' }
$d = Invoke-Api GET "$base/$probeId"
if ($d.data.status -ne 0) { throw "DTO 防线失效：注入的 status=3 被写进了库，实际=$($d.data.status)" }
if ($d.data.currentPrice -ne 100.00) { throw "DTO 防线失效：注入的 currentPrice 生效了，实际=$($d.data.currentPrice)" }
if ($d.data.bidCount -ne 0) { throw "DTO 防线失效：注入的 bidCount 生效了，实际=$($d.data.bidCount)" }
if ($d.data.goodsId -ne $probeId) { throw "DTO 防线失效：注入的 goodsId=999999 生效了" }
Invoke-Api DELETE "$base/$probeId" | Out-Null
Write-Output 'OK  请求体注入 status/currentPrice/bidCount/goodsId 全部无效（DTO 结构性隔离）'

# ========== 3. 按房间查列表 ==========
$r = Invoke-Api GET "$base`?roomId=1"
Show 'GET /goods?roomId=1  列表（不过滤状态）' $r
$r = Invoke-Api GET "$base`?roomId=1&status=1"
Show 'GET /goods?roomId=1&status=1  列表（竞拍中，应为空）' $r

# ========== 4. 编辑（乐观锁：必须带回 GET 拿到的 version）==========
$editable = Invoke-Api GET "$base/$goodsId"
$put = [ordered]@{
    roomId          = $editable.data.roomId
    sellerId        = $editable.data.sellerId
    goodsName       = '和田玉手串 🎋 编号A-07（已改标题）'
    goodsImg        = $editable.data.goodsImg
    detail          = '<p>图文详情走 PUT 全量更新</p>'
    startPrice      = 299.00
    stepPrice       = 100.00
    fixedPrice      = $null
    durationSeconds = 600
    version         = $editable.data.version
}
$r = Invoke-Api PUT "$base/$goodsId" $put
Show 'PUT /goods/{id}  编辑（带 version）' $r

# 【列职责分离断言】本轮真实发现：详情与列表共用了不含 detail 的列清单，
# 导致 PUT 写进去的 detail 在 GET 详情里永远是 null。下面两条断言把两个方向都钉住：
#   详情必须返回 detail（否则详情接口没详情）
#   列表必须不返回 detail（否则窄查询被改回宽查询，列表页自杀式载重）
# 注意第二条是“断言它为 null”，这不是验 bug，而是验一个**刻意的性能决策**。
# 性能约定如果没有断言看着，重构时不会被任何测试拦住。
$d = Invoke-Api GET "$base/$goodsId"
if ($null -eq $d.data.detail) { throw '详情接口未返回 detail 大列（列清单被合并了？）' }
if ($d.data.version -ne $editable.data.version + 1) {
    throw "乐观锁未递增：应为 $($editable.data.version + 1)，实际 $($d.data.version)"
}
if ($null -ne $d.data.fixedPrice) { throw 'PUT 传了 fixedPrice:null，但库里没被清空（全量更新语义失效）' }
$lst = Invoke-Api GET "$base`?roomId=1"
if ($null -ne $lst.data[0].detail) { throw '列表接口返回了 detail 大列（窄查询被改宽）' }
Write-Output 'OK  详情含 detail / 列表不含 detail / version 递增 / fixedPrice 能被置空'

# 再 PUT 一次用同一个旧 version —— 必须失败，这就是乐观锁在生效。
# 【必须包 try/catch】上一版没包，导致这一个用例直接把整个脚本打断，
# 后面的 DELETE 和四个负例根本没执行 —— 而脚本“看起来跑完了”，输出里还有前四条成功。
# 教训：**断言“它应该失败”的用例，必须把失败路径写进结构里**；
# 否则 $ErrorActionPreference='Stop' 下，一次预期失败 = 一次测试中止，
# 你会得到“测试很脆、动不动报错”的错误印象，而真正需要看的用例被后面遮住了。
# 现在用 Invoke-ApiFail 而不是 try/catch：失败路径已经写进函数结构里，
# 而且断言从"抛异常了"升级到"HTTP 409 + code 40901"。
# 为何这个升级重要：旧版只要求"失败"，而服务端 NullPointerException 也算失败 ——
# 把一个真 bug 当成了乐观锁生效的证据。
$stale = Invoke-ApiFail PUT "$base/$goodsId" $put
Assert-Reject 'PUT 复用旧 version（乐观锁冲突）' 409 40901 $stale

# 不带 version —— 必须被 service 层拦住，而不是误报版本冲突。
# 【为什么不用 $put.Clone()】上一轮踩过：[ordered]@{} 是 OrderedDictionary，
# 它的 Clone() 是 ICloneable 的显式接口实现，PS 5.1 按方法名调用解析不到，直接 MethodNotFound。
# 跟 Java 里 Cloneable.clone() 是 protected 同一种坑：能实现接口 ≠ 能按名字调到方法。
$putNoVersion = @{}
foreach ($k in $put.Keys) { $putNoVersion[$k] = $put[$k] }
$putNoVersion.Remove('version')
# 这里要区分两种失败：缺 version 应得到 400/40002（service 层拦住了），
# 而不是 409/40901（说明没拦住、直接打到 SQL 的 "WHERE version = NULL" 上去了）。
# 两者在旧版脚本里看起来一模一样（都是"失败了"），但它们指向完全相反的结论。
$noVer = Invoke-ApiFail PUT "$base/$goodsId" $putNoVersion
Assert-Reject 'PUT 缺 version（应提示必须回传，而不是误报版本冲突）' 400 40002 $noVer

# ========== 5. 删除（状态守卫：当前 status=0 应能删掉）==========
$r = Invoke-Api DELETE "$base/$goodsId"
Show 'DELETE /goods/{id}  未开始状态，应成功' $r

# 删完再删一次 —— 必须是 404 + 40401，而不是静默成功，也不是 500。
# 这同时验证了 delete 里的原因判定：DELETE 返回 0 行后点查，发现记录不存在 → GOODS_NOT_FOUND。
# （若拍品存在但已开拍，同一条路径会给出 409/40902 —— 两种原因不再混叠成一句话）
$again = Invoke-ApiFail DELETE "$base/$goodsId"
Assert-Reject 'DELETE 第二次（拍品已不存在）' 404 40401 $again

# ========== 6. 校验规则负例（业务层）==========
# 表驱动 + 每条带期望码。两类 400 必须分清：
#   40000 = Bean Validation 注解拦下的单字段错误（根本没进 service）
#   40001 = service 里的跨字段规则（一口价 < 起拍价，注解表达不了）
# 分清它们才能证明"校验责任划分"真的是按计划落地的，
# 而不是所有东西都挤在一处、或两处重复写。
foreach ($case in @(
        @{ name = 'stepPrice=0（会导致任意加价恒合法）'; s = 400; c = 40000; body = @{ roomId = 1; sellerId = 1; goodsName = 'x'; startPrice = 10; stepPrice = 0; durationSeconds = 60 } },
        @{ name = 'fixedPrice < startPrice（跨字段规则）'; s = 400; c = 40001; body = @{ roomId = 1; sellerId = 1; goodsName = 'x'; startPrice = 100; stepPrice = 10; fixedPrice = 50; durationSeconds = 60 } },
        @{ name = '超长名称（防静默截断）'; s = 400; c = 40000; body = @{ roomId = 1; sellerId = 1; goodsName = ('A' * 200); startPrice = 10; stepPrice = 5; durationSeconds = 60 } },
        @{ name = 'duration 超 4 小时'; s = 400; c = 40000; body = @{ roomId = 1; sellerId = 1; goodsName = 'x'; startPrice = 10; stepPrice = 5; durationSeconds = 999999 } },
        @{ name = '缺 roomId'; s = 400; c = 40000; body = @{ sellerId = 1; goodsName = 'x'; startPrice = 10; stepPrice = 5; durationSeconds = 60 } },
        @{ name = 'goodsName 为空白字符串'; s = 400; c = 40000; body = @{ roomId = 1; sellerId = 1; goodsName = '   '; startPrice = 10; stepPrice = 5; durationSeconds = 60 } },
        @{ name = 'startPrice 传了非数字（JSON 解析失败）'; s = 400; c = 40000; body = @{ roomId = 1; sellerId = 1; goodsName = 'x'; startPrice = 'abc'; stepPrice = 5; durationSeconds = 60 } }
    )) {
    $actual = Invoke-ApiFail POST $base $case.body
    Assert-Reject $case.name $case.s $case.c $actual
}

# ========== 7. 协议层负例（全局异常处理器是否把标准 MVC 异常接住了）==========
# 【这组用例存在的唯一理由】
# 一旦写了 @ExceptionHandler(Exception.class) 兜底，Spring 内置的
# "标准 MVC 异常 → 4xx" 映射就会被抢走，全部变成 500。
# 这些错误本该是客户端责任，变成 500 就会污染线上 5xx 告警。
# 所以每接一个标准异常，就要在这里钉一条用例，否则下次重构时默默退化没人知道。
$root = 'http://localhost:8080'
foreach ($case in @(
        @{ name = 'GET /goods 缺必填参数 roomId'; s = 400; c = 40000; m = 'GET'; u = "$base" },
        @{ name = 'GET /goods/abc 路径参数类型不匹配'; s = 400; c = 40000; m = 'GET'; u = "$base/abc" },
        @{ name = 'GET /goods/99999999 拍品不存在'; s = 404; c = 40401; m = 'GET'; u = "$base/99999999" },
        @{ name = 'POST /goods/1 方法不被允许'; s = 405; c = 40500; m = 'POST'; u = "$base/1" },
        @{ name = 'GET /不存在的路径'; s = 404; c = 40400; m = 'GET'; u = "$root/definitely-not-a-route" }
    )) {
    $actual = Invoke-ApiFail $case.m $case.u
    Assert-Reject $case.name $case.s $case.c $actual
}

# ========== 8. 成功响应的结构也得钉住 ==========
# 业务码从 200 改成了 20000，这是一次对前端不兼容的变更。
# 不断言就会默默漂移；断言了，改动时必须主动来这里更新，形成一道确认仪式。
$probe = Invoke-Api POST $base @{ roomId = 1; sellerId = 1; goodsName = '结构断言用'; startPrice = 10; stepPrice = 5; durationSeconds = 60 }
if ($probe.code -ne 20000) { throw "成功响应的业务码应为 20000，实际=$($probe.code)" }
if ($probe.msg -ne '操作成功') { throw "成功响应的文案应为'操作成功'，实际=$($probe.msg)（旧版拼错为 sucess）" }
# 响应体的字段名必须恰好是 code / msg / data 三个。
# 【为何要钉这个】本轮真实踩过：Result 上多加了一个 public getHttpStatus()，
# Jackson 就把它当成属性序列化出去，响应体里凭空多了 "httpStatus":200。
# 编译不报错、启动不报错、其他断言也照样全部通过 —— 只有对比字段清单才能发现。
# 教训：往一个会被序列化的类上加 public 方法，就是在悄悄改 API 契约。
$names = ($probe.PSObject.Properties | ForEach-Object { $_.Name } | Sort-Object) -join ','
if ($names -ne 'code,data,msg') {
    throw "响应体字段应恰好为 code,data,msg，实际=$names（Result 上是否多了 public getter？）"
}
Invoke-Api DELETE "$base/$($probe.data)" | Out-Null
Write-Output "OK  成功响应结构：字段恰好为 $names / code=20000 / msg=$($probe.msg) / data=新建 ID"

Write-Output ''
Write-Output '========== 冒烟测试全部断言通过 =========='
Write-Output '所有负例已断言到 HTTP 状态 + 5 位业务码，不再有"返回 500 也算通过"的盲区。'
