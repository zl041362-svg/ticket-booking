[CmdletBinding()]
param(
    [ValidateSet('dev', 'test', 'demo')]
    [string]$Profile = 'dev',
    [ValidateRange(1, 65535)]
    [int]$Port = 8080,
    [string]$LanAddress,
    [string]$AdminCredentialFile
)


# Compatibility entry for existing commands and acceptance records.
& (Join-Path $PSScriptRoot 'internal/dev/Start-Local.ps1') @PSBoundParameters
