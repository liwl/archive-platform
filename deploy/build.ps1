<#
.SYNOPSIS
    构建归档控制台应用包并放入 deploy/app/，可选直接构建 Docker 镜像。

.DESCRIPTION
    本脚本在「开发机」执行；部署机只需要 Docker 与 deploy/app/archive-console.jar。
    执行顺序：
      1) mvn clean package（可用 -SkipMaven 跳过）
      2) 把 archive-console\target\archive-console-1.0.0.jar 复制为 deploy\app\archive-console.jar
      3) 可选 docker build（-Docker）

    注意：mvn clean 会删除 target/。若 IntelliJ 中正在运行 archive-console，
          Windows 下 jar 文件被占用会导致构建失败，请先停止该运行实例。

.PARAMETER SkipMaven
    跳过 Maven 构建，直接使用已有的 archive-console\target\archive-console-1.0.0.jar。

.PARAMETER SkipTests
    跳过单元测试（等价于 mvn -DskipTests）。默认跑全部测试。

.PARAMETER MavenPath
    指定 mvn.cmd 的完整路径。留空时依次尝试：$env:M2_HOME\bin\mvn.cmd → PATH 中的 mvn.cmd。

.PARAMETER Docker
    应用包就位后继续执行 docker build。

.PARAMETER ImageTag
    Docker 镜像标签，默认 archive-console:1.0.0。

.EXAMPLE
    .\deploy\build.ps1

.EXAMPLE
    .\deploy\build.ps1 -SkipTests -Docker -ImageTag archive-console:1.0.0
#>
[CmdletBinding()]
param(
    [switch]$SkipMaven,
    [switch]$SkipTests,
    [string]$MavenPath = '',
    [switch]$Docker,
    [string]$ImageTag = 'archive-console:1.0.0'
)

$ErrorActionPreference = 'Stop'

$deployDir = Split-Path -Parent $MyInvocation.MyCommand.Definition
$rootDir   = Split-Path -Parent $deployDir
$appDir    = Join-Path $deployDir 'app'
$libDir    = Join-Path $appDir 'lib'
$jarName   = 'archive-console.jar'
$targetJar = Join-Path $rootDir 'archive-console\target\archive-console-1.0.0.jar'

function Write-Step([string]$msg) { Write-Host ("==> " + $msg) -ForegroundColor Cyan }

New-Item -ItemType Directory -Force -Path $appDir | Out-Null
New-Item -ItemType Directory -Force -Path $libDir | Out-Null

if (-not $SkipMaven) {
    $mvn = $MavenPath
    if (-not $mvn) {
        if ($env:M2_HOME -and (Test-Path (Join-Path $env:M2_HOME 'bin\mvn.cmd'))) {
            $mvn = Join-Path $env:M2_HOME 'bin\mvn.cmd'
        }
        else {
            $found = Get-Command mvn.cmd -ErrorAction SilentlyContinue
            if ($found) { $mvn = $found.Source }
        }
    }
    if (-not $mvn) {
        throw '未找到 Maven。请设置 M2_HOME 环境变量，或用 -MavenPath 指定 mvn.cmd 的完整路径。'
    }

    Write-Step "Maven 构建（$mvn）"
    $mvnArgs = @('-B', 'clean', 'package')
    if ($SkipTests) { $mvnArgs += '-DskipTests' }
    Push-Location $rootDir
    try {
        & $mvn @mvnArgs
        if ($LASTEXITCODE -ne 0) { throw "Maven 构建失败，退出码 $LASTEXITCODE" }
    }
    finally {
        Pop-Location
    }
}

if (-not (Test-Path $targetJar)) {
    throw "未找到应用包：$targetJar（使用 -SkipMaven 时请先自行执行 mvn package）"
}

Write-Step '复制应用包到 deploy/app/'
$dst = Join-Path $appDir $jarName
Copy-Item -Path $targetJar -Destination $dst -Force

Write-Host ('应用包: ' + $dst)
Write-Host ('大小  : ' + [math]::Round((Get-Item $dst).Length / 1MB, 2) + ' MB')
Write-Host ('SHA256: ' + (Get-FileHash -Path $dst -Algorithm SHA256).Hash)

if ($Docker) {
    $dc = Get-Command docker -ErrorAction SilentlyContinue
    if (-not $dc) { throw '未找到 docker 命令，无法构建镜像。' }
    Write-Step "Docker 构建：$ImageTag"
    & docker build -t $ImageTag $deployDir
    if ($LASTEXITCODE -ne 0) { throw "docker build 失败，退出码 $LASTEXITCODE" }
    Write-Host ('镜像构建完成：' + $ImageTag)
    Write-Host ('启动：cd ' + $deployDir + ' && docker compose up -d')
}
else {
    Write-Step '完成。下一步：把 deploy/ 目录整体拷到部署机，执行 docker compose up -d'
}
