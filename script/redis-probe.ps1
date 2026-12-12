# ============================================================================
# Redis 能力探针（阶段0 前置验收）
# ============================================================================
#
# 【为什么不用 redis-cli】
# 本机没装 redis-cli，Redis 跑在 Docker 容器里。为了一次性验收去装客户端工具，
# 等于给「验证」这件事引入一个新的依赖 —— 而验证工具本身也可能是坏的
# （本项目已经为这条铁律付过三次学费）。
#
# 【为什么直接说 RESP 协议】
# Redis 的协议是纯文本、逐行可解析的，二十行 PowerShell 就够。
# 这样做还有一个额外好处：探针验证的是「从本机 TCP 连过去、按协议收发」
# 这条**真实链路**，而不是某个客户端工具自己的抽象。
# 应用将来走 Lettuce 连的也是同一条链路。
#
# 【验收的四项能力及其版本门槛】
#   ZADD 的 GT / LT 选项   Redis 6.2+   阶段1-4 排名更新：只有新分数更高才覆盖
#   GETDEL                 Redis 6.2+   阶段1-7 取走并删除幂等键，原子一步
#   FUNCTION LOAD/LIST     Redis 7.0+   阶段1-3 出价校验脚本以函数库形式常驻
# 版本差一点，失败会发生在阶段1 的运行期而不是现在 —— 所以必须现在验。
#
# 用法：powershell -File script\redis-probe.ps1
# 退出码：0 = 四项全过；1 = 有失败项。
# ============================================================================

$ErrorActionPreference = 'Stop'
$Host_ = '127.0.0.1'
$Port = 6379
$ProbePrefix = 'livebid:probe:'

# ----------------------------------------------------------------------------
# RESP 客户端的最小实现
# ----------------------------------------------------------------------------
$script:stream = $null

function Open-Redis {
    $client = New-Object Net.Sockets.TcpClient
    $client.Connect($Host_, $Port)
    $client.NoDelay = $true
    $script:stream = $client.GetStream()
    return $client
}

# 从流里读一行（到 CRLF 为止），返回不含 CRLF 的字符串。
# 逐字节读：数据量极小（一次探针总共几 KB），不值得为性能引入缓冲层 ——
# 一旦缓冲，bulk string 的「精确读 N 字节」就会和缓冲层打架。
function Read-Line {
    $bytes = New-Object System.Collections.Generic.List[byte]
    $buf = New-Object byte[] 1
    while ($true) {
        $n = $script:stream.Read($buf, 0, 1)
        if ($n -le 0) { throw '连接被对端关闭' }
        if ($buf[0] -eq 0x0D) {                       # CR：下一个字节必须是 LF
            $script:stream.Read($buf, 0, 1) | Out-Null
            break
        }
        $bytes.Add($buf[0])
    }
    return [Text.Encoding]::UTF8.GetString($bytes.ToArray())
}

# 精确读 n 字节，再吞掉结尾的 CRLF。
function Read-Bytes([int]$n) {
    $out = New-Object byte[] $n
    $got = 0
    while ($got -lt $n) {
        $r = $script:stream.Read($out, $got, $n - $got)
        if ($r -le 0) { throw '连接被对端关闭' }
        $got += $r
    }
    $crlf = New-Object byte[] 2
    $script:stream.Read($crlf, 0, 2) | Out-Null
    return [Text.Encoding]::UTF8.GetString($out)
}

# 解析一个 RESP 回复。返回值用一个 hashtable 描述：
#   @{ kind = 'status'|'error'|'int'|'bulk'|'array'; value = ... }
# kind=error 时 value 是错误文本 —— 探针正是靠它判断「命令不被支持」。
function Read-Reply {
    $line = Read-Line
    switch -Wildcard ($line) {
        '+*' { return @{ kind = 'status'; value = $line.Substring(1) } }
        '-*' { return @{ kind = 'error';  value = $line.Substring(1) } }
        ':*' { return @{ kind = 'int';    value = [long]$line.Substring(1) } }
        '$*' {
            $len = [int]$line.Substring(1)
            if ($len -lt 0) { return @{ kind = 'bulk'; value = $null } }   # nil
            return @{ kind = 'bulk'; value = Read-Bytes $len }
        }
        '**' {
            $count = [int]$line.Substring(1)
            $items = @()
            for ($i = 0; $i -lt $count; $i++) { $items += ,(Read-Reply) }
            return @{ kind = 'array'; value = $items }
        }
        default { throw "无法识别的 RESP 首字节: $line" }
    }
}

# 发一条命令。参数按 RESP 数组编码：*<n>\r\n$<len>\r\n<arg>\r\n...
function Send-Command([string[]]$cmd) {
    $sb = New-Object Text.StringBuilder
    [void]$sb.Append("*$($cmd.Count)`r`n")
    foreach ($arg in $cmd) {
        # 长度必须按**字节**算，不是按字符：中文参数在 UTF-8 下字节数 > 字符数。
        # 本探针的参数全是 ASCII，但写错这里会得到一个永远等不到回复的死锁。
        $b = [Text.Encoding]::UTF8.GetByteCount($arg)
        [void]$sb.Append("`$$b`r`n$arg`r`n")
    }
    $payload = [Text.Encoding]::UTF8.GetBytes($sb.ToString())
    $script:stream.Write($payload, 0, $payload.Length)
    $script:stream.Flush()
    return Read-Reply
}

function Close-Redis($client) {
    if ($script:stream) { $script:stream.Close() }
    if ($client) { $client.Close() }
}

# ----------------------------------------------------------------------------
# 探针主体
# ----------------------------------------------------------------------------
$failures = @()
function Report([string]$name, [bool]$ok, [string]$detail) {
    $mark = if ($ok) { 'PASS' } else { 'FAIL' }
    Write-Output ("  [{0}] {1,-28} {2}" -f $mark, $name, $detail)
    if (-not $ok) { $script:failures += $name }
}

$client = $null
try {
    $client = Open-Redis
    Write-Output "=== Redis 能力探针 -> ${Host_}:${Port} ==="

    # -- 1. 连通性 -----------------------------------------------------------
    $r = Send-Command @('PING')
    Report 'PING' ($r.kind -eq 'status' -and $r.value -eq 'PONG') "reply=$($r.value)"

    # -- 2. 版本 -------------------------------------------------------------
    $info = (Send-Command @('INFO', 'server')).value
    $ver = ($info -split "`r`n" | Where-Object { $_ -like 'redis_version:*' }) -replace 'redis_version:', ''
    $major = [int]($ver.Split('.')[0])
    Report 'version >= 7.0' ($major -ge 7) "redis_version=$ver"

    # -- 3. ZADD GT / LT -----------------------------------------------------
    # GT 语义：新分数**更高**才覆盖。先写 2，再用更低的 1 去 GT，应被拒绝（返回 0 个新增）；
    # 随后用 LT 写 1，应生效。两次都必须是整数回复 —— 旧版本会回 -ERR syntax error。
    $key = $ProbePrefix + 'zset'
    Send-Command @('DEL', $key) | Out-Null
    $r1 = Send-Command @('ZADD', $key, 'GT', '2', 'm1')
    $r2 = Send-Command @('ZADD', $key, 'GT', '1', 'm1')     # 更低分 + GT -> 不更新
    # ★ 取分数必须紧跟在 GT 那次之后、LT 那次之前。
    #   第一版把 ZSCORE 放在了 LT 后面，于是读到的是被 LT 降下来的 1，
    #   再拿它去断言「GT 拒绝后分数仍是 2」—— 探针自己制造了一个假失败。
    $scoreAfterGt = (Send-Command @('ZSCORE', $key, 'm1')).value
    $r3 = Send-Command @('ZADD', $key, 'LT', '1', 'm1')     # 更低分 + LT -> 更新
    $scoreAfterLt = (Send-Command @('ZSCORE', $key, 'm1')).value
    $gtOk = ($r1.kind -eq 'int') -and ($r2.kind -eq 'int') -and ($r2.value -eq 0) -and ($scoreAfterGt -eq '2')
    $ltOk = ($r3.kind -eq 'int') -and ($scoreAfterLt -eq '1')
    Report 'ZADD GT' $gtOk "add2=$($r1.value) gt-lower=$($r2.value) score-still=$scoreAfterGt"
    Report 'ZADD LT' $ltOk "lt-lower=$($r3.value) score-now=$scoreAfterLt"
    if ($r2.kind -eq 'error') { Write-Output ("        GT 报错: " + $r2.value) }

    # -- 4. GETDEL -----------------------------------------------------------
    # 原子地「取走并删除」。验三步：SET 成功 -> GETDEL 拿到值 -> 再 GET 是 nil。
    $kkey = $ProbePrefix + 'str'
    Send-Command @('SET', $kkey, 'v1') | Out-Null
    $g1 = Send-Command @('GETDEL', $kkey)
    $g2 = Send-Command @('GET', $kkey)
    $ok = ($g1.kind -eq 'bulk') -and ($g1.value -eq 'v1') -and ($g2.kind -eq 'bulk') -and ($null -eq $g2.value)
    Report 'GETDEL' $ok "got=$($g1.value) then-get=$($g2.value)"
    if ($g1.kind -eq 'error') { Write-Output ("        GETDEL 报错: " + $g1.value) }

    # -- 5. FUNCTION（Lua 函数库）---------------------------------------------
    # 阶段1-3 要把出价校验脚本以 FUNCTION LOAD 常驻，而不是每次 EVAL 传脚本正文。
    # 这里真加载一个再调用再删除，比只 LIST 更能证明链路可用。
    $fnName = $ProbePrefix.Replace(':', '') + 'fn'
    $lua = "#!lua name=$fnName`nredis.register_function{function_name='$fnName',callback=function(k,a) return a[1] end,flags={'no-writes'}}"
    # 先清掉可能残留的同名函数，忽略错误
    Send-Command @('FUNCTION', 'DELETE', $fnName) | Out-Null
    $l1 = Send-Command @('FUNCTION', 'LOAD', $lua)
    $l2 = Send-Command @('FCALL', $fnName, '0', 'hello')
    $l3 = Send-Command @('FUNCTION', 'DELETE', $fnName)
    # ★ FUNCTION LOAD 的回复是 **bulk string**（新函数的名字），不是 simple status。
    #   第一版断言了 kind -eq 'status'，于是三项全对却报 FAIL —— 又是探针自己的错。
    #   FUNCTION DELETE 才是 simple status（+OK）。
    $ok = ($l1.kind -eq 'bulk') -and ($l2.kind -eq 'bulk') -and ($l2.value -eq 'hello') -and ($l3.kind -eq 'status')
    Report 'FUNCTION LOAD/FCALL' $ok "load=$($l1.value) fcall=$($l2.value) delete=$($l3.value)"
    if ($l1.kind -eq 'error') { Write-Output ("        FUNCTION LOAD 报错: " + $l1.value) }

    # -- 清理 ----------------------------------------------------------------
    Send-Command @('DEL', $key, $kkey) | Out-Null

    Write-Output "=== 结果：$(if ($failures.Count -eq 0) { '全部通过' } else { ('失败 ' + ($failures -join ', ')) }) ==="
}
catch {
    Write-Output ("探针异常: " + $_.Exception.Message)
    $failures += 'exception'
}
finally {
    Close-Redis $client
}

if ($failures.Count -gt 0) { exit 1 }
exit 0
