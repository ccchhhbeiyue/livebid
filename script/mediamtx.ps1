# ============================================================================
# 阶段 2-3：本机 MediaMTX（WHIP/WHEP）容器启停脚本
#
# 用法：
#   powershell -NoProfile -ExecutionPolicy Bypass -File script\mediamtx.ps1 up
#   powershell -NoProfile -ExecutionPolicy Bypass -File script\mediamtx.ps1 down
#   powershell -NoProfile -ExecutionPolicy Bypass -File script\mediamtx.ps1 status
#
# 【为什么用 Docker 容器】
# 一条命令拉起、配置以只读卷挂载入库（infra/mediamtx/mediamtx.yml），不污染宿主环境。
# 本机 Docker Hub 直连超时，镜像经国内镜像站拉取后 docker tag 回官方名再使用。
# 【为什么端口只绑 127.0.0.1】
# 开发期 MediaMTX 未启用鉴权，不应把推拉流端口暴露到局域网。
# ============================================================================
param(
    [ValidateSet('up', 'down', 'status')]
    [string]$Action = 'up'
)
$ErrorActionPreference = 'Stop'
$container = 'livebid-mediamtx'
$image = 'bluenviron/mediamtx:latest'
$repoRoot = Split-Path -Parent $PSScriptRoot
$configFile = Join-Path $repoRoot 'infra\mediamtx\mediamtx.yml'

function Test-ContainerExists {
    return [bool](docker ps -a --filter "name=^/${container}$" --format '{{.ID}}')
}

switch ($Action) {
    'up' {
        if (-not (Test-Path -LiteralPath $configFile)) {
            throw "找不到 MediaMTX 配置：$configFile"
        }
        if (Test-ContainerExists) {
            $running = docker ps --filter "name=^/${container}$" --format '{{.ID}}'
            if ($running) {
                Write-Output "MediaMTX 已在运行（${container}）；改配置后请先 down 再 up"
            } else {
                docker start $container | Out-Null
                Write-Output "已启动已有容器 ${container}"
            }
        } else {
            docker run -d --name $container `
                -p 127.0.0.1:8889:8889/tcp `
                -p 127.0.0.1:8189:8189/udp `
                -p 127.0.0.1:9997:9997/tcp `
                -v "${configFile}:/mediamtx.yml:ro" `
                $image | Out-Null
            Write-Output "已创建并启动容器 ${container}"
        }
        Start-Sleep -Seconds 1
        docker logs --tail 10 $container
    }
    'down' {
        if (Test-ContainerExists) {
            docker rm -f $container | Out-Null
            Write-Output "已移除容器 ${container}"
        } else {
            Write-Output "容器 ${container} 不存在"
        }
    }
    'status' {
        if (-not (Test-ContainerExists)) {
            Write-Output "容器 ${container} 不存在"
            exit 1
        }
        docker ps -a --filter "name=^/${container}$" --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}'
        try {
            $r = Invoke-WebRequest -UseBasicParsing -TimeoutSec 3 'http://127.0.0.1:9997/v3/paths/list'
            Write-Output "API 可达：$($r.Content)"
        } catch {
            Write-Output "API 不可达：$($_.Exception.Message)"
        }
    }
}
