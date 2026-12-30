# ============================================================================
# 阶段1-6 d1 冒烟：落锤函数 settle 的 Lua 语义
#
# 直接用 redis-cli 调 FCALL，不经过应用 —— 自测（BidFunctionLoader）验的是
# "应用 ↔ 函数库"链路，这里验的是 Lua 本身的语义，两边互为对照。
#
# 重点验五件事：
#   1. 三态：未到期 / 到期冻结 / 热态不存在；
#   2. 冻结的原子性：到期那一刻热态键就没了，此后出价必然被拒（一货不卖两人）；
#   3. 快照完整：价、人、次、最新出价时刻、extendCount 五项都在（2-1 取消顺延后恒 0，
#      热态里没播种也按缺省 0 兜底），且无人出价时返回空串而非 nil 截断；
#   4. 每手重置：任意有效出价无条件把 endMillis 重置为 now + 静默 + 确认（替代原防绝杀顺延）；
#   5. 旧热态拒出价：热态缺 quietMillis/confirmMillis（旧规则播种）时出价返回 STATUS_NOT_ALLOW。
# ============================================================================

$ErrorActionPreference = 'Stop'
# 阶段5-4：Redis 容器名兼容两种形态——本地开发 my-redis / compose livebid-redis
$redisC = if ($env:LIVEBID_REDIS_CONTAINER) { $env:LIVEBID_REDIS_CONTAINER } elseif (& docker ps --filter 'name=^/livebid-redis$' --filter 'status=running' -q 2>$null) { 'livebid-redis' } else { 'my-redis' }
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$pass = 0; $fail = 0
function Report([string]$name, [bool]$ok, [string]$detail) {
    if ($ok) { $script:pass++; Write-Output "通过  $name  $detail" }
    else     { $script:fail++; Write-Output "失败  $name  $detail" }
}

# 原样返回 redis-cli 的每一行（不过滤空行）：空串是 settle 的合法返回值，
# 过滤掉就没法断言"无人出价时 topUserId 是空串"。
# 函数名不能叫 R —— PowerShell 里 r 是 Invoke-History 的别名，会把调用解析成历史命令。
#
# 【FCALL 的函数名只能用裸名，不能写「库名.函数名」】
# 实测 Redis 8.10.1：FCALL livebid.settle 报 "ERR Function not found"，FCALL settle 正常。
# 更隐蔽的错法是写成 FCALL livebid settle 2 ... —— Redis 把 "livebid" 当函数名、
# "settle" 当 numkeys，报的仍是 "Function not found"：错误指向函数名，
# 真实原因却是参数错位，极易误判成"函数没注册进 Redis"而白查一通。
# Java 侧（BidHotStateStore）传的也是裸名，两边保持一致。
function Invoke-Redis([string[]]$redisArgs) {
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $out = & docker exec $redisC redis-cli @redisArgs 2>$null
    $ErrorActionPreference = $prevEap
    # 前面那个逗号不能省：PowerShell 的函数返回会把数组摊平进管道，
    # 只有一行输出时调用方拿到的是字符串本身，$r[0] 取到的就成了「第一个字符」而不是第一行。
    # 实测踩过：TTL -1 被读成 "-"，endMillis 被读成 "1"，于是"结束时刻被推后"这类断言
    # 全在拿一个字符比大小。用一元逗号把数组整体包一层，调用方拿到的就永远是数组。
    return ,@($out)
}

$now = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
$past = $now - 1000

# ---- 0 前置：函数库里确实有 settle ------------------------------------------
$fl = (Invoke-Redis @('FUNCTION', 'LIST', 'LIBRARYNAME', 'livebid')) -join ' '
Report '函数库 livebid 含 settle' ($fl -match 'settle') "命中=$($fl -match 'settle')"

# ---- 1 未到期 ----------------------------------------------------------------
$key = 'bid:probe:goods:1'; $rankKey = 'bid:probe:rank:1'
Invoke-Redis @('DEL', $key, $rankKey) | Out-Null
$end = $now + 3600000
# 新规则（2-1）热态字段：price/step/endMillis/count/topUserId/topBidTimeMillis/quietMillis/confirmMillis。
# 这里刻意不播 extendCount：落锤快照的 extendCount 应走缺省兜底 0（见场景 2 断言）。
Invoke-Redis @('HSET', $key, 'price', '10000', 'step', '1000', 'endMillis', "$end", 'count', '2',
    'topUserId', '9001', 'topBidTimeMillis', "$now",
    'quietMillis', '5000', 'confirmMillis', '5000') | Out-Null
Invoke-Redis @('ZADD', $rankKey, '10000', '9001') | Out-Null

$r = Invoke-Redis @('FCALL', 'settle', '2', $key, $rankKey, "$now", '3600')
Report '未到期返回 NOT_DUE(21)' ($r.Count -ge 2 -and $r[0] -eq '21') "返回=$($r -join ',')"
Report 'NOT_DUE 回带当前 endMillis' ($r.Count -ge 2 -and $r[1] -eq "$end") "回带=$($r[1]) 预期=$end"
$ex = (Invoke-Redis @('EXISTS', $key))[0]
Report '未到期不冻结（热态键仍在）' ($ex -eq '1') "EXISTS=$ex"

# ---- 2 到期冻结 + 快照 -------------------------------------------------------
Invoke-Redis @('HSET', $key, 'endMillis', "$past") | Out-Null
$r = Invoke-Redis @('FCALL', 'settle', '2', $key, $rankKey, "$now", '3600')
Report '到期返回 SETTLE_OK(20)' ($r.Count -ge 6 -and $r[0] -eq '20') "返回=$($r -join ',')"
Report '快照 成交价=10000 分' ($r[1] -eq '10000') "price=$($r[1])"
Report '快照 最高出价人=9001' ($r[2] -eq '9001') "topUserId=$($r[2])"
Report '快照 出价次数=2' ($r[3] -eq '2') "count=$($r[3])"
Report '快照 最新出价时刻正确' ($r[4] -eq "$now") "topBidTime=$($r[4])"
Report '快照 extendCount=0（2-1 取消顺延恒 0；热态未播种也缺省兜底）' ($r[5] -eq '0') "extendCount=$($r[5])"
$ex = (Invoke-Redis @('EXISTS', $key))[0]
Report '到期即冻结（热态键已删）' ($ex -eq '0') "EXISTS=$ex"
$ttl = (Invoke-Redis @('TTL', $rankKey))[0]
Report '排名键拿到过期时间而非被删' ([int]$ttl -gt 0) "TTL=$ttl"
$card = (Invoke-Redis @('ZCARD', $rankKey))[0]
Report '排名内容仍在（落锤后仍可展示最终榜单）' ($card -eq '1') "ZCARD=$card"

# ---- 3 重复落锤 --------------------------------------------------------------
$r = Invoke-Redis @('FCALL', 'settle', '2', $key, $rankKey, "$now", '3600')
Report '重复落锤返回 NOT_FOUND(22)' ($r.Count -ge 1 -and $r[0] -eq '22') "返回=$($r -join ',')"

# ---- 4 冻结后出价必被拒（互斥的另一半）---------------------------------------
$r = Invoke-Redis @('FCALL', 'bid', '2', $key, $rankKey, '12000', '9002', "$now")
Report '冻结后出价被拒 STATUS_NOT_ALLOW(1)' ($r.Count -ge 1 -and $r[0] -eq '1') "返回=$($r -join ',')"

# ---- 5 无人出价：空串而不是 nil 截断 -----------------------------------------
$key2 = 'bid:probe:goods:2'; $rankKey2 = 'bid:probe:rank:2'
Invoke-Redis @('DEL', $key2, $rankKey2) | Out-Null
Invoke-Redis @('HSET', $key2, 'price', '10000', 'step', '1000', 'endMillis', "$past",
    'count', '0', 'quietMillis', '5000', 'confirmMillis', '5000') | Out-Null
$r = Invoke-Redis @('FCALL', 'settle', '2', $key2, $rankKey2, "$now", '0')
Report '无人出价也返回 SETTLE_OK' ($r.Count -ge 6 -and $r[0] -eq '20') "返回=$($r -join ',')"
Report '无人出价时 topUserId 是空串' ($r[2] -eq '') "topUserId=[$($r[2])]"
Report '空串没让返回数组截断（仍是 6 位）' ($r.Count -ge 6) "条数=$($r.Count)"
# 无人出价时排名 ZSet 压根不存在（ZSet 没有成员就没有键），所以这里只能看到"键不存在"的 -2，
# 它证明不了 settle 没调 EXPIRE —— 真正验"不设过期"要另起一个带排名键的用例（见 5b）。
$ttl2 = (Invoke-Redis @('TTL', $rankKey2))[0]
Report '无人出价时不存在排名键（TTL=-2）' ($ttl2 -eq '-2') "TTL=$ttl2"

# ---- 5b rankTtl=0：排名键必须保持"永不过期" -----------------------------------
# 上一节验不了这件事：没人出价就没有排名键，TTL 只能读到 -2。
# 这里显式造一个带成员的排名键，才能区分"没设过期（-1）"与"键被删了（-2）"。
$key5 = 'bid:probe:goods:5'; $rankKey5 = 'bid:probe:rank:5'
Invoke-Redis @('DEL', $key5, $rankKey5) | Out-Null
Invoke-Redis @('HSET', $key5, 'price', '10000', 'step', '1000', 'endMillis', "$past",
    'count', '1', 'topUserId', '9001', 'topBidTimeMillis', "$now",
    'quietMillis', '5000', 'confirmMillis', '5000') | Out-Null
Invoke-Redis @('ZADD', $rankKey5, '10000', '9001') | Out-Null
$r = Invoke-Redis @('FCALL', 'settle', '2', $key5, $rankKey5, "$now", '0')
$ttl5 = (Invoke-Redis @('TTL', $rankKey5))[0]
Report 'rankTtl=0 时落锤成功' ($r.Count -ge 6 -and $r[0] -eq '20') "返回=$($r -join ',')"
Report 'rankTtl=0 时排名键不设过期（TTL=-1）' ($ttl5 -eq '-1') "TTL=$ttl5"
$card5 = (Invoke-Redis @('ZCARD', $rankKey5))[0]
Report 'rankTtl=0 时排名内容仍在' ($card5 -eq '1') "ZCARD=$card5"

# ---- 6 字段残缺：交给兜底而不是瞎猜 ------------------------------------------
$key3 = 'bid:probe:goods:3'; $rankKey3 = 'bid:probe:rank:3'
Invoke-Redis @('DEL', $key3, $rankKey3) | Out-Null
Invoke-Redis @('HSET', $key3, 'price', '10000', 'count', '1') | Out-Null
$r = Invoke-Redis @('FCALL', 'settle', '2', $key3, $rankKey3, "$now", '3600')
Report 'endMillis 缺失返回 NOT_FOUND(22)' ($r.Count -ge 1 -and $r[0] -eq '22') "返回=$($r -join ',')"
$ex3 = (Invoke-Redis @('EXISTS', $key3))[0]
Report '字段残缺时不动热态键（留给 bid_record 兜底）' ($ex3 -eq '1') "EXISTS=$ex3"

# ---- 6b 旧规则热态缺 quietMillis/confirmMillis：出价必须被拒 -----------------
# 2-1 上线前播种的热态（只有 price/step/endMillis/count）没有两段时长字段。
# 此时若拿缺省值硬算，会给出一个错误的结束时刻；按"不处于竞拍"拒绝，
# 让该拍品按既有 endMillis 由落锤扫描正常收尾。
$key6 = 'bid:probe:goods:6'; $rankKey6 = 'bid:probe:rank:6'
Invoke-Redis @('DEL', $key6, $rankKey6) | Out-Null
Invoke-Redis @('HSET', $key6, 'price', '10000', 'step', '1000', 'endMillis', "$($now + 60000)", 'count', '0') | Out-Null
$r = Invoke-Redis @('FCALL', 'bid', '2', $key6, $rankKey6, '11000', '9001', "$now")
Report '缺规则时长的旧热态出价被拒 STATUS_NOT_ALLOW(1)' ($r.Count -ge 1 -and $r[0] -eq '1') "返回=$($r -join ',')"
$ex6 = (Invoke-Redis @('EXISTS', $key6))[0]
$price6 = (Invoke-Redis @('HGET', $key6, 'price'))[0]
Report '被拒后热态不被改动（价格仍是 10000）' ($ex6 -eq '1' -and $price6 -eq '10000') "EXISTS=$ex6 price=$price6"
# 补齐两段时长后同一笔出价立刻可接受 —— 证明刚才的拒绝确实源于缺字段，
# 而不是价格不足或时间窗口过期。
Invoke-Redis @('HSET', $key6, 'quietMillis', '5000', 'confirmMillis', '5000') | Out-Null
$r = Invoke-Redis @('FCALL', 'bid', '2', $key6, $rankKey6, '11000', '9001', "$now")
Report '补齐两段时长后出价恢复可接受' ($r.Count -ge 8 -and $r[0] -eq '0') "返回=$($r -join ',')"

# ---- 7 每手重置：无条件把结束时刻重置为 now + 静默 + 确认 --------------------
$key4 = 'bid:probe:goods:4'; $rankKey4 = 'bid:probe:rank:4'
Invoke-Redis @('DEL', $key4, $rankKey4) | Out-Null
$end4 = $now + 3000          # 原结束时刻：3 秒后
Invoke-Redis @('HSET', $key4, 'price', '10000', 'step', '1000', 'endMillis', "$end4", 'count', '0',
    'quietMillis', '5000', 'confirmMillis', '5000') | Out-Null
$r = Invoke-Redis @('FCALL', 'bid', '2', $key4, $rankKey4, '11000', '9001', "$now")
$endExpected = $now + 5000 + 5000
Report '首手出价被接受' ($r.Count -ge 8 -and $r[0] -eq '0') "返回=$($r -join ',')"
Report '返回值带出重置后的结束时刻（now+静默+确认）' ($r[5] -eq "$endExpected") "返回=$($r[5]) 预期=$endExpected"
$newEnd = (Invoke-Redis @('HGET', $key4, 'endMillis'))[0]
Report '热态 endMillis 精确等于 now+10000（无条件重置，非顺延）' ($newEnd -eq "$endExpected") "原=$end4 现=$newEnd"

$r = Invoke-Redis @('FCALL', 'settle', '2', $key4, $rankKey4, "$now", '3600')
Report '重置后此刻未到期 → NOT_DUE' ($r.Count -ge 2 -and $r[0] -eq '21') "返回=$($r -join ',')"
Report 'NOT_DUE 回带的是重置后的 endMillis' ($r[1] -eq $newEnd) "回带=$($r[1]) 热态=$newEnd"

# 边界：判定时刻恰好等于 endMillis 也算到期（落锤 >=，出价 >，两者互补）
$r = Invoke-Redis @('FCALL', 'settle', '2', $key4, $rankKey4, "$newEnd", '3600')
Report '判定时刻 == endMillis 即到期（与出价的 > 互补）' ($r.Count -ge 6 -and $r[0] -eq '20') "返回=$($r -join ',')"
Report '快照 extendCount=0（2-1 取消顺延恒 0）' ($r[5] -eq '0') "extendCount=$($r[5])"

# ---- 清理 --------------------------------------------------------------------
foreach ($k in @($key, $rankKey, $key2, $rankKey2, $key3, $rankKey3, $key4, $rankKey4, $key5, $rankKey5, $key6, $rankKey6)) {
    Invoke-Redis @('DEL', $k) | Out-Null
}

Write-Output ''
Write-Output "========== 落锤函数 d1 冒烟：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
