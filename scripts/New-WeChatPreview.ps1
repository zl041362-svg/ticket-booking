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


# Compatibility entry for existing commands and acceptance records.
& (Join-Path $PSScriptRoot 'dev/New-WeChatPreview.ps1') @PSBoundParameters
