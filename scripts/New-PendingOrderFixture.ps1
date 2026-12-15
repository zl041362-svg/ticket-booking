#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [PSCredential]$TouristCredential,

    [ValidateRange(1, 65535)]
    [int]$Port = 18081
)


# Compatibility entry for existing commands and acceptance records.
& (Join-Path $PSScriptRoot 'test/New-PendingOrderFixture.ps1') @PSBoundParameters
