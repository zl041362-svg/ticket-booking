#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateSet('all', 'backend', 'build', 'checks')]
    [string]$Scope = 'all',
    [string]$RunRoot = '',
    [string]$TestClass = '',
    [string]$MySqlBin = '',
    [string]$Mvn17 = '',
    [switch]$WeChat,
    [switch]$Competition,
    [string]$AppId = '',
    [string]$ApiOrigin = 'http://127.0.0.1:8080',
    [switch]$SkipInstall
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$internal = Join-Path $PSScriptRoot 'internal'
if (-not $RunRoot) {
    $RunRoot = Join-Path $repo ('草稿\verify\' + (Get-Date -Format 'yyyyMMdd-HHmmssfff'))
} elseif (-not [IO.Path]::IsPathRooted($RunRoot)) {
    $RunRoot = Join-Path $repo $RunRoot
}
$RunRoot = [IO.Path]::GetFullPath($RunRoot)
if (Test-Path -LiteralPath $RunRoot) { throw '验收输出目录已存在，请使用新的批次路径。' }
New-Item -ItemType Directory -Path $RunRoot | Out-Null

$script:passed = @()
$script:failed = @()

function Invoke-DeliveryStep {
    param([string]$Name, [scriptblock]$Action)
    Write-Host ''
    Write-Host ("[验收] " + $Name)
    $global:LASTEXITCODE = 0
    $ok = $false
    $code = 0
    try {
        & $Action
        $code = $LASTEXITCODE
        if ($code -eq 0 -or $null -eq $code) { $ok = $true }
    } catch {
        Write-Host ("[错误] " + $_.Exception.Message)
        $code = 1
    }
    if ($ok) {
        $script:passed += $Name
        Write-Host ("[通过] " + $Name)
    } else {
        $script:failed += $Name
        Write-Host ("[失败] " + $Name + " (exit " + $code + ")")
    }
}

$psExe = (Get-Process -Id $PID).Path

if ($Scope -eq 'all') {
    Invoke-DeliveryStep '环境检查' {
        & (Join-Path $PSScriptRoot 'Test-Environment.ps1')
        if ($LASTEXITCODE -ne 0) { throw 'Test-Environment failed' }
    }
}

if ($Scope -eq 'all' -or $Scope -eq 'backend') {
    Invoke-DeliveryStep '后端完整回归' {
        $argList = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File',
            (Join-Path $internal 'test\m55\Invoke-M55Regression.ps1'),
            '-RepoRoot', $repo, '-RunRoot', (Join-Path $RunRoot 'backend'))
        if ($Competition) { $argList += @('-M41Rounds', '20', '-M59ClosureRounds', '5') }
        else { $argList += @('-M41Rounds', '1', '-M59ClosureRounds', '1') }
        if ($TestClass) { $argList += @('-TestClass', $TestClass) }
        if ($MySqlBin) { $argList += @('-MySqlBin', $MySqlBin) }
        if ($Mvn17) { $argList += @('-Mvn17', $Mvn17) }
        & $psExe @argList
        if ($LASTEXITCODE -ne 0) { throw ("Invoke-M55Regression exit " + $LASTEXITCODE) }
    }
}

if ($Scope -eq 'all' -or $Scope -eq 'build') {
    foreach ($app in @('admin-web', 'tourist-web')) {
        $appName = $app
        $appDir = Join-Path $repo $appName
        Invoke-DeliveryStep ($appName + ' 构建') {
            Push-Location $appDir
            try {
                if (-not $SkipInstall -and -not (Test-Path (Join-Path $appDir 'node_modules'))) {
                    & npm.cmd ci --prefer-offline
                    if ($LASTEXITCODE -ne 0) { throw ($appName + ' 依赖安装失败') }
                }
                & npm.cmd run build
                if ($LASTEXITCODE -ne 0) { throw ($appName + ' 构建失败') }
            } finally {
                Pop-Location
            }
        }
    }
    if ($Scope -eq 'all' -or $WeChat -or $AppId) {
        Invoke-DeliveryStep '微信小程序编译' {
            $wechatArgs = @{ ApiOrigin = $ApiOrigin }
            if ($AppId) { $wechatArgs.AppId = $AppId }
            & (Join-Path $PSScriptRoot 'Build-WeChat.ps1') @wechatArgs
            if ($LASTEXITCODE -ne 0) { throw '小程序编译失败。' }
        }
    }
}

if ($Scope -eq 'all' -or $Scope -eq 'checks') {
    $checks = @(
        @{ Name = 'M5.1 页面逻辑'; File = (Join-Path $internal 'test\Check-M51Pages.cjs'); Args = @() },
        @{ Name = 'M5.2/M5.3 页面逻辑'; File = (Join-Path $internal 'test\Check-M52Pages.cjs'); Args = @() },
        @{ Name = 'M5.3 页面逻辑'; File = (Join-Path $internal 'test\Check-M53Pages.cjs'); Args = @() },
        @{ Name = 'M5.6 周边组件逻辑'; File = (Join-Path $internal 'test\m56\Check-M56Nearby.mjs'); Args = @() },
        @{ Name = 'M5.5 微信票面逻辑'; File = (Join-Path $internal 'test\m55\weixin\check-m55-ticket.cjs'); Args = @('--strict') }
    )
    foreach ($c in $checks) {
        $checkName = $c.Name
        $checkFile = $c.File
        $checkArgs = @($c.Args)
        Invoke-DeliveryStep $checkName {
            & node.exe $checkFile @checkArgs
            if ($LASTEXITCODE -ne 0) { throw ("node exit " + $LASTEXITCODE) }
        }
    }
}

[ordered]@{ completedAt = (Get-Date).ToString('o'); scope = $Scope; competition = [bool]$Competition; passed = $script:passed; failed = $script:failed } | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $RunRoot 'summary.json') -Encoding utf8
Write-Host ''
Write-Host ("[完成] 通过 {0} 项，失败 {1} 项，输出目录：{2}" -f $script:passed.Count, $script:failed.Count, $RunRoot)
if ($script:failed.Count -gt 0) {
    foreach ($f in $script:failed) { Write-Host ("  - " + $f) }
    exit 1
}
exit 0
