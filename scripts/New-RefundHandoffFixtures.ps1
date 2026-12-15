#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)][pscredential]$AdminCredential,
    [Parameter(Mandatory)][pscredential]$TouristCredential,
    [ValidateSet('Prepare','SettleFailure')][string]$Phase = 'Prepare',
    [ValidateRange(1,65535)][int]$Port = 18083,
    [ValidatePattern('^[a-f0-9]{12}$')][string]$RunId
)


# Compatibility entry for existing commands and acceptance records.
& (Join-Path $PSScriptRoot 'test/New-RefundHandoffFixtures.ps1') @PSBoundParameters
