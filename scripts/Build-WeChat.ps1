#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidatePattern('^wx[0-9a-fA-F]{16}$')]
    [string]$AppId,
    [uri]$ApiOrigin = ($env:TICKET_API_ORIGIN ?? 'http://127.0.0.1:8080'),
    [switch]$PassThru
)


# Compatibility entry for existing commands and acceptance records.
& (Join-Path $PSScriptRoot 'internal/build/Build-WeChat.ps1') @PSBoundParameters
