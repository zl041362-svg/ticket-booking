#requires -Version 7.0
[CmdletBinding()]
param([switch]$WeChatPreview)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../Local-Environment.ps1')

$java = Get-TicketBookingJava
Assert-TicketBookingJava17 $java
$maven = Get-TicketBookingMaven
$mysql = Get-TicketBookingMysqlClient
$node = Get-Command node.exe -ErrorAction Stop
$npm = Get-Command npm.cmd -ErrorAction Stop
$jdk = Split-Path -Parent (Split-Path -Parent $java)

Invoke-TicketBookingWithEnvironment -Settings @{ JAVA_HOME = $jdk } -Action {
    & $maven --version
    if ($LASTEXITCODE -ne 0) { throw 'Maven 环境检查失败。' }
}
& $mysql --version
if ($LASTEXITCODE -ne 0) { throw 'MySQL 客户端检查失败。' }
& $node.Source --version
if ($LASTEXITCODE -ne 0) { throw 'Node.js 环境检查失败。' }
& $npm.Source --version
if ($LASTEXITCODE -ne 0) { throw 'npm 环境检查失败。' }
$null = Get-TicketBookingPomPath
if ($WeChatPreview) { Write-Output "微信开发者工具 CLI $(Get-TicketBookingWeChatCli)" }
Write-Output '本机工具入口检查通过。'
