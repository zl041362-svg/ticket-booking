#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidatePattern('^wx[0-9a-fA-F]{16}$')]
    [string]$AppId,
    [string]$LanAddress,
    [ValidateRange(1, 65535)]
    [int]$Port = 8080
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Local-Environment.ps1')
if (!$LanAddress) {
    $configuredOrigin = $null
    if (![uri]::TryCreate($env:TICKET_API_ORIGIN, [UriKind]::Absolute, [ref]$configuredOrigin) -or
        $configuredOrigin.Scheme -ne 'http' -or $configuredOrigin.AbsolutePath -ne '/' -or
        $configuredOrigin.Query -or $configuredOrigin.Fragment -or $configuredOrigin.UserInfo) {
        throw '请配置局域网后端地址 TICKET_API_ORIGIN，或通过 -LanAddress 和 -Port 指定。'
    }
    if ($PSBoundParameters.ContainsKey('Port') -and $Port -ne $configuredOrigin.Port) {
        throw '-Port 与 TICKET_API_ORIGIN 的端口不一致。'
    }
    $LanAddress = $configuredOrigin.Host
    $Port = $configuredOrigin.Port
}
Assert-TicketBookingLanAddress $LanAddress

$origin = "http://${LanAddress}:$Port"
$sessionUrl = "$origin/api/v1/sessions/DEMO-AM-001"
try {
    $session = Invoke-RestMethod -Uri $sessionUrl -NoProxy -TimeoutSec 5
} catch {
    throw "无法访问演示场次接口 $sessionUrl。请先在同一网卡与端口上启动演示后端。"
}
if ($session.code -ne 'DEMO-AM-001' -or !$session.attractionName -or $null -eq $session.quota.available) {
    throw "接口 $sessionUrl 未返回预期的演示场次数据。"
}

$cli = Get-Command wechatidecli.cmd -ErrorAction Stop
$build = & (Join-Path $PSScriptRoot 'Build-WeChat.ps1') -AppId $AppId -ApiOrigin $origin -PassThru
$qr = Join-Path $build.Parent.FullName '微信真机预览.jpg'
& $cli.Source preview --project $build.FullName --qr-format image --qr-output $qr 2>&1 |
    ForEach-Object { "$_" -replace 'wx[0-9a-fA-F]{16}', '[AppID]' } | Out-Host
if ($LASTEXITCODE -ne 0) { throw "微信开发者工具生成预览失败，退出码 $LASTEXITCODE。" }
if (!(Test-Path -LiteralPath $qr -PathType Leaf) -or (Get-Item -LiteralPath $qr).Length -le 0) {
    throw '微信开发者工具未生成预览二维码图片。'
}
Get-Item -LiteralPath $qr
