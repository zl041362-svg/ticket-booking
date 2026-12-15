#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string]$LanAddress,
    [ValidateRange(1, 65535)]
    [int]$Port = 8080,
    [ValidateRange(1, 65535)]
    [int]$AdminPort = 5173
)


# Compatibility entry for existing commands and acceptance records.
& (Join-Path $PSScriptRoot 'test/Invoke-M0RenameCheck.ps1') @PSBoundParameters
