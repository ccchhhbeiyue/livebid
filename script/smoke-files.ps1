# ============================================================================
# 阶段2-2/a 冒烟测试：媒体上传通道（POST /files/upload + /uploads/** 静态访问）
#
# 验的五件事：
#   1. 鉴权门：匿名 401、观众 403、商家放行（默认拒绝 + 角色闸门两道）；
#   2. 内容白名单：按魔数识别类型（图片 JPG/PNG/WEBP/GIF，视频 MP4/WebM），
#      伪装的 HTML/文本被 400 拒掉；落盘扩展名取识别出的真实类型，
#      客户端文件名（含 ../ 穿越）完全不起作用；
#   3. 静态访问：返回的 /uploads/yyyyMM/<uuid>.<ext> 匿名 GET 可达、字节一致、
#      Content-Type 按扩展名推断；不存在的路径走统一 404 JSON；
#   4. 分型大小上限：全局 multipart 上限 50MB（按视频放行），图片 5MB 在服务层
#      按识别出的真实类型判 —— 5.5MB 图片被拒 400、5.5MB 视频放行；
#   5. 缺 part / 非 multipart / 空文件：统一 400 + 明确文案（不是 500）。
#
# 清理：上传产生的文件在结尾按返回的 url 逐个删除（uploads/ 不进版本库，但也不留垃圾）。
# ============================================================================

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$root = 'http://localhost:8080'
$repoRoot = Split-Path -Parent $PSScriptRoot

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

# multipart 上传：part 名固定 file；fileName 与 contentType 由调用方给（模拟客户端伪造）
function Invoke-Upload([byte[]]$bytes, [string]$fileName, [string]$contentType, [string]$token) {
    $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, "$root/files/upload")
    $form = New-Object System.Net.Http.MultipartFormDataContent
    $fileContent = [System.Net.Http.ByteArrayContent]::new([byte[]]$bytes)
    if ($contentType) {
        $fileContent.Headers.ContentType = [System.Net.Http.Headers.MediaTypeHeaderValue]::Parse($contentType)
    }
    $form.Add($fileContent, 'file', $fileName)
    $req.Content = $form
    if ($token) { $req.Headers.Add('Authorization', "Bearer $token") }
    $resp = $client.SendAsync($req).GetAwaiter().GetResult()
    $respBytes = $resp.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()
    $json2 = if ($respBytes.Length -gt 0) { [System.Text.Encoding]::UTF8.GetString($respBytes) | ConvertFrom-Json } else { $null }
    return [pscustomobject]@{ Status = [int]$resp.StatusCode; Json = $json2 }
}

function Invoke-Download([string]$url) {
    $resp = $client.GetAsync($url).GetAwaiter().GetResult()
    $bytes = $resp.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()
    $ct = if ($resp.Content.Headers.ContentType) { [string]$resp.Content.Headers.ContentType } else { '' }
    return [pscustomobject]@{ Status = [int]$resp.StatusCode; Bytes = $bytes; ContentType = $ct }
}

$mysql = 'C:\Program Files\MySQL\MySQL Server 8.4\bin\mysql.exe'
function Invoke-MySql([string]$sql) {
    $q = @('--default-character-set=utf8mb4', '-h', '127.0.0.1', '-P', '3306',
        ('-u' + $env:DB_USERNAME), ('--password=' + $env:DB_PASSWORD), 'live_bid', '-e', $sql)
    $prevEap = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    & $mysql @q 2>$null | Out-Null
    $ErrorActionPreference = $prevEap
}

$savedUrls = New-Object System.Collections.Generic.List[string]
$urlPattern = '^/uploads/\d{6}/[0-9a-f]{32}\.(png|jpg|gif|webp|mp4|webm)$'

# ---- 0 准备：商家令牌（role=1）与观众令牌（role=0） --------------------------
$sellerCred = @{ username = 'smoke_files_seller'; nickname = '上传冒烟商家'; password = 'pass1234' }
Invoke-Case POST "$root/users" $sellerCred $null | Out-Null
Invoke-MySql "update user_account set role=1 where username='smoke_files_seller'"
$sellerLogin = Invoke-Case POST "$root/users/login" $sellerCred $null
$sellerToken = $sellerLogin.Json.data.accessToken
if (-not $sellerToken) { throw '拿不到商家令牌，无法继续' }

$audCred = @{ username = 'smoke_files_aud'; nickname = '上传冒烟观众'; password = 'pass1234' }
Invoke-Case POST "$root/users" $audCred $null | Out-Null
$audLogin = Invoke-Case POST "$root/users/login" $audCred $null
$audToken = $audLogin.Json.data.accessToken
if (-not $audToken) { throw '拿不到观众令牌，无法继续' }
Write-Output "准备  商家令牌 role=$($sellerLogin.Json.data.role) / 观众令牌 role=$($audLogin.Json.data.role)"

# 素材：一张真实的 1x1 PNG；一组 JPEG 魔数头；MP4 最小 ftyp box；WebM EBML 头含 "webm" DocType
$pngBytes = [Convert]::FromBase64String('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==')
$jpgBytes = [byte[]](0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01)
$mp4Head = [byte[]](0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6F, 0x6D, 0x00, 0x00, 0x02, 0x00, 0x69, 0x73, 0x6F, 0x6D, 0x69, 0x73, 0x6F, 0x32)
$webmHead = [byte[]](@(0x1A, 0x45, 0xDF, 0xA3, 0x9F, 0x42, 0x86, 0x81, 0x01, 0x42, 0xF7, 0x81, 0x01, 0x42, 0xF2, 0x81, 0x04, 0x42, 0xF3, 0x81, 0x08, 0x42, 0x82, 0x84) + [System.Text.Encoding]::ASCII.GetBytes('webm'))
$htmlBytes = [System.Text.Encoding]::UTF8.GetBytes('<html><body><script>alert(1)</script></body></html>')

# ---- 1 鉴权门 ----------------------------------------------------------------
$r = Invoke-Upload $pngBytes 'a.png' 'image/png' $null
Report '匿名上传被拒 401/40102' ($r.Status -eq 401 -and $r.Json.code -eq 40102) "HTTP=$($r.Status) code=$($r.Json.code)"

$r = Invoke-Upload $pngBytes 'a.png' 'image/png' $audToken
Report '观众上传被拒 403/40300' ($r.Status -eq 403 -and $r.Json.code -eq 40300 -and $r.Json.msg -eq '观众无权上传文件') "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"

# ---- 2 合法图片上传：PNG 成功、url 规范、匿名可达且字节一致 ---------------------
$r = Invoke-Upload $pngBytes 'test.png' 'image/png' $sellerToken
$ok = ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $r.Json.data.url -match $urlPattern -and $r.Json.data.url.EndsWith('.png') -and $r.Json.data.size -eq $pngBytes.Length)
Report '商家上传 PNG 成功' $ok "url=$($r.Json.data.url) size=$($r.Json.data.size)"
$pngUrl = $r.Json.data.url
if ($pngUrl) { $savedUrls.Add($pngUrl) }

$d = Invoke-Download "$root$pngUrl"
$sameBytes = ($d.Bytes.Length -eq $pngBytes.Length)
if ($sameBytes) { for ($i = 0; $i -lt $pngBytes.Length; $i++) { if ($d.Bytes[$i] -ne $pngBytes[$i]) { $sameBytes = $false; break } } }
Report '上传结果匿名可访问且字节一致' ($d.Status -eq 200 -and $sameBytes) "HTTP=$($d.Status) bytes=$($d.Bytes.Length)"
Report '静态响应 Content-Type 按扩展名推断' ($d.ContentType -like 'image/png*') "Content-Type=$($d.ContentType)"

# ---- 3 图片类型判定看内容：PNG 内容起名 fake.jpg 也按 png 落盘 ------------------
$r = Invoke-Upload $pngBytes 'fake.jpg' 'image/jpeg' $sellerToken
$ok = ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $r.Json.data.url.EndsWith('.png'))
Report '扩展名/Content-Type 伪造不影响落盘类型' $ok "内容 PNG + 名字 fake.jpg → url=$($r.Json.data.url)"
if ($r.Json.data.url) { $savedUrls.Add($r.Json.data.url) }

# JPEG 魔数：任意文件名（含中文）都落成 .jpg
$r = Invoke-Upload $jpgBytes '拍品 主图.jpeg' 'image/jpeg' $sellerToken
$ok = ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $r.Json.data.url.EndsWith('.jpg'))
Report 'JPEG 魔数识别落盘 .jpg' $ok "url=$($r.Json.data.url)"
if ($r.Json.data.url) { $savedUrls.Add($r.Json.data.url) }

# ---- 4 视频：MP4 / WebM 魔数识别、静态访问 Content-Type ------------------------
$r = Invoke-Upload $mp4Head 'clip.mp4' 'video/mp4' $sellerToken
$ok = ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $r.Json.data.url -match $urlPattern -and $r.Json.data.url.EndsWith('.mp4') -and $r.Json.data.size -eq $mp4Head.Length)
Report '商家上传 MP4 成功' $ok "url=$($r.Json.data.url) size=$($r.Json.data.size)"
$mp4Url = $r.Json.data.url
if ($mp4Url) { $savedUrls.Add($mp4Url) }

$d = Invoke-Download "$root$mp4Url"
Report 'MP4 匿名可访问且 Content-Type=video/mp4' ($d.Status -eq 200 -and $d.Bytes.Length -eq $mp4Head.Length -and $d.ContentType -like 'video/mp4*') "HTTP=$($d.Status) Content-Type=$($d.ContentType)"

$r = Invoke-Upload $webmHead 'clip.webm' 'video/webm' $sellerToken
$ok = ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $r.Json.data.url.EndsWith('.webm'))
Report 'WebM 魔数识别落盘 .webm' $ok "url=$($r.Json.data.url)"
if ($r.Json.data.url) { $savedUrls.Add($r.Json.data.url) }

# ---- 5 内容白名单反面：HTML 伪装图片/视频 → 400/40000 ---------------------------
$r = Invoke-Upload $htmlBytes 'evil.jpg' 'image/jpeg' $sellerToken
Report 'HTML 伪装图片被拒 400' ($r.Status -eq 400 -and $r.Json.code -eq 40000 -and $r.Json.msg -like '*仅支持*') "HTTP=$($r.Status) msg=$($r.Json.msg)"

$r = Invoke-Upload $htmlBytes 'evil.mp4' 'video/mp4' $sellerToken
Report 'HTML 伪装视频被拒 400' ($r.Status -eq 400 -and $r.Json.code -eq 40000 -and $r.Json.msg -like '*仅支持*') "HTTP=$($r.Status) msg=$($r.Json.msg)"

# ---- 6 空文件 / 缺 part / 非 multipart：一律 400（不是 500） -----------------
$r = Invoke-Upload ([byte[]]@()) 'empty.png' 'image/png' $sellerToken
Report '空文件被拒 400' ($r.Status -eq 400 -and $r.Json.code -eq 40000 -and $r.Json.msg -eq '请选择要上传的文件') "HTTP=$($r.Status) msg=$($r.Json.msg)"

# 用 JSON 请求体打上传端点：不是 multipart，file 参数为 null → 业务校验 400
$r = Invoke-Case POST "$root/files/upload" @{ file = 'not-a-multipart' } $sellerToken
Report '非 multipart 请求被拒 400（不炸 500）' ($r.Status -eq 400 -and $r.Json.code -eq 40000 -and $r.Json.msg -eq '请选择要上传的文件') "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"

# ---- 7 路径穿越文件名：名字里的 ../ 不参与落盘路径 ----------------------------
$r = Invoke-Upload $pngBytes '../../evil.png' 'image/png' $sellerToken
$ok = ($r.Status -eq 200 -and $r.Json.data.url -match $urlPattern -and $r.Json.data.url -notlike '*..*')
Report '路径穿越文件名不影响落盘路径' $ok "url=$($r.Json.data.url)"
if ($r.Json.data.url) { $savedUrls.Add($r.Json.data.url) }

# ---- 8 分型大小上限：5.5MB 图片拒、5.5MB 视频放行 ------------------------------
$bigLen = 5 * 1024 * 1024 + 512 * 1024
$bigImgBytes = New-Object byte[] $bigLen
[Array]::Copy($pngBytes, $bigImgBytes, $pngBytes.Length)   # 保留 PNG 魔数，确保按图片类型判上限
$r = Invoke-Upload $bigImgBytes 'big.png' 'image/png' $sellerToken
Report '5.5MB 图片被拒 400（图片上限 5MB）' ($r.Status -eq 400 -and $r.Json.code -eq 40000 -and $r.Json.msg -like '*图片不能超过 5MB*') "HTTP=$($r.Status) code=$($r.Json.code) msg=$($r.Json.msg)"

$bigVideoBytes = New-Object byte[] $bigLen
[Array]::Copy($mp4Head, $bigVideoBytes, $mp4Head.Length)   # 保留 MP4 魔数，按视频类型判上限
$r = Invoke-Upload $bigVideoBytes 'big.mp4' 'video/mp4' $sellerToken
$ok = ($r.Status -eq 200 -and $r.Json.code -eq 20000 -and $r.Json.data.size -eq $bigLen -and $r.Json.data.url.EndsWith('.mp4'))
Report '5.5MB 视频放行（视频上限 50MB）' $ok "HTTP=$($r.Status) url=$($r.Json.data.url) size=$($r.Json.data.size)"
if ($r.Json.data.url) { $savedUrls.Add($r.Json.data.url) }

# ---- 9 静态访问反面：不存在的图片 → 404/40400 统一 JSON -----------------------
$r = Invoke-Case GET "$root/uploads/199901/00000000000000000000000000000000.png" $null $null
Report '不存在的静态图片 404 JSON' ($r.Status -eq 404 -and $r.Json.code -eq 40400) "HTTP=$($r.Status) code=$($r.Json.code)"

# ---- 10 清理：删除本轮上传的文件 ----------------------------------------------
$removed = 0
foreach ($u in $savedUrls) {
    $rel = $u.TrimStart('/').Replace('/', '\')
    $full = Join-Path $repoRoot $rel
    if (Test-Path -LiteralPath $full) { Remove-Item -LiteralPath $full -Force; $removed++ }
}
$r = Invoke-Download "$root$pngUrl"
Report '清理后上传文件不再可达' ($savedUrls.Count -gt 0 -and $removed -eq $savedUrls.Count -and $r.Status -eq 404) "removed=$removed/$($savedUrls.Count) GET=$($r.Status)"

# ---- 汇总 -------------------------------------------------------------------
Write-Output ''
Write-Output "========== 媒体上传冒烟结果：通过 $pass / 失败 $fail =========="
if ($fail -gt 0) { exit 1 }
exit 0
