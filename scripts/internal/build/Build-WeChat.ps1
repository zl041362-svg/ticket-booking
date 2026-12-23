#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidatePattern('^wx[0-9a-fA-F]{16}$')]
    [string]$AppId,
    [uri]$ApiOrigin = ($env:TICKET_API_ORIGIN ?? 'http://127.0.0.1:8080'),
    [switch]$PassThru
)

$ErrorActionPreference = 'Stop'
if (!$ApiOrigin.IsAbsoluteUri -or $ApiOrigin.Scheme -notin @('http', 'https') -or
    $ApiOrigin.AbsolutePath -ne '/' -or $ApiOrigin.Query -or $ApiOrigin.Fragment -or $ApiOrigin.UserInfo) {
    throw '接口地址需要是 HTTP 或 HTTPS 的站点地址，例如 http://192.168.1.20:8080。'
}

. (Join-Path $PSScriptRoot '../Local-Environment.ps1')
$root = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$source = Join-Path $root 'weixing'
$runtime = Join-Path $root '草稿/weixing-build'
$lockName = 'package-lock.json'
$sourceLock = Join-Path $source $lockName
$runtimeLock = Join-Path $runtime $lockName
$compiler = Join-Path $runtime 'node_modules/.bin/uni.cmd'
if (!(Test-Path -LiteralPath $sourceLock -PathType Leaf)) {
    throw '小程序源码缺少 package-lock.json。'
}
if (!(Test-Path -LiteralPath $compiler -PathType Leaf)) {
    [void][IO.Directory]::CreateDirectory($runtime)
    Copy-Item -LiteralPath @((Join-Path $source 'package.json'), $sourceLock) -Destination $runtime
    & npm.cmd --prefix $runtime ci --prefer-offline --no-audit --no-fund
    if ($LASTEXITCODE -ne 0) { throw '小程序依赖安装失败。' }
} elseif (!(Test-Path -LiteralPath $runtimeLock -PathType Leaf) -or
    (Get-FileHash -LiteralPath $runtimeLock).Hash -ne (Get-FileHash -LiteralPath $sourceLock).Hash) {
    throw '草稿构建环境的依赖版本与小程序锁文件不一致。'
}

$buildId = Get-Date -Format 'yyyyMMdd-HHmmssfff'
$build = Join-Path $runtime "runs/$buildId"
$projectDirectory = Join-Path $build 'weixing'
$inputDirectory = Join-Path $projectDirectory 'src'
$outputDirectory = Join-Path $build 'mp-weixin'
if (Test-Path -LiteralPath $build) { throw "本轮构建目录已存在：$build" }
[void][IO.Directory]::CreateDirectory($projectDirectory)
Copy-Item -LiteralPath (Join-Path $root 'shared') -Destination $build -Recurse
Copy-Item -LiteralPath @(
    (Join-Path $source 'src')
    (Join-Path $source 'index.html')
    (Join-Path $source 'vite.config.js')
    (Join-Path $source 'package.json')
) -Destination $projectDirectory -Recurse

if ($AppId) {
    $manifestPath = Join-Path $inputDirectory 'manifest.json'
    $manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
    $manifest.'mp-weixin'.appid = $AppId
    $manifest | ConvertTo-Json -Depth 15 | Set-Content -LiteralPath $manifestPath -Encoding utf8NoBOM
}

Push-Location $projectDirectory
try {
    Invoke-TicketBookingWithEnvironment -Settings @{
        UNI_INPUT_DIR = $inputDirectory
        UNI_OUTPUT_DIR = $outputDirectory
        TICKET_API_ORIGIN = $ApiOrigin.GetLeftPart([UriPartial]::Authority)
    } -Action {
        & $compiler build -p mp-weixin | Out-Host
        if ($LASTEXITCODE -ne 0) { throw "小程序编译失败，退出码 $LASTEXITCODE。" }
    }
} finally {
    Pop-Location
}

$projectPath = Join-Path $outputDirectory 'project.config.json'
if (!(Test-Path -LiteralPath $projectPath -PathType Leaf)) { throw '缺少微信开发者工具项目配置。' }
if ($AppId) {
    $project = Get-Content -LiteralPath $projectPath -Raw | ConvertFrom-Json
    if ($project.appid -ne $AppId) { throw '编译产物没有使用本轮指定的 AppID。' }
}
if ($PassThru) {
    Get-Item -LiteralPath $outputDirectory
} else {
    Write-Output "请在微信开发者工具导入：$outputDirectory"
}
