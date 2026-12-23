[CmdletBinding()]
param([switch]$WeChatPreview)

$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'internal/deploy/Test-Environment.ps1') @PSBoundParameters
exit $LASTEXITCODE
