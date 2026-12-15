#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateRange(1, 65535)]
    [int]$Port = 18080
)


# Compatibility entry for existing commands and acceptance records.
& (Join-Path $PSScriptRoot 'test/Verify-Foundation.ps1') @PSBoundParameters
