#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)][pscredential]$AdminCredential,
    [Parameter(Mandatory)][pscredential]$TouristCredential,
    [ValidateSet('Prepare','SettleFailure')][string]$Phase = 'Prepare',
    [ValidateRange(1,65535)][int]$Port = 18083,
    [ValidatePattern('^[a-f0-9]{12}$')][string]$RunId
)

$ErrorActionPreference = 'Stop'
$api = "http://127.0.0.1:$Port/api/v1"
$output = Join-Path $PSScriptRoot '../../草稿/M2.2/交接夹具'
New-Item -ItemType Directory -Path $output -Force | Out-Null
if (!$RunId) {
    if ($Phase -eq 'SettleFailure') { throw 'SettleFailure 需要 Prepare 返回的 RunId。' }
    $RunId = [guid]::NewGuid().ToString('N').Substring(0, 12)
}
$path = Join-Path $output "$RunId.json"

function Call-Api([string]$Method, [string]$Path, [hashtable]$Headers, [hashtable]$Body) {
    $request = @{ Method=$Method; Uri="$api$Path"; NoProxy=$true; TimeoutSec=10 }
    if ($Headers) { $request.Headers = $Headers }
    if ($Body) {
        $request.ContentType = 'application/json; charset=utf-8'
        $request.Body = $Body | ConvertTo-Json -Compress
    }
    Invoke-RestMethod @request
}

function Login([pscredential]$Credential, [string]$Prefix) {
    $auth = Call-Api Post "$Prefix/auth/login" $null @{
        username = $Credential.UserName
        password = $Credential.GetNetworkCredential().Password
    }
    @{ Authorization = "Bearer $($auth.token)" }
}

function Approve-Refund([string]$RefundNo, [string]$Suffix) {
    Call-Api Post "/admin/refund-applications/$RefundNo/approval" $adminHeaders @{
        requestId = "m22-handoff-$RunId-$Suffix"
    } | Out-Null
}

function Read-Refund([string]$OrderNo, [string]$Expected) {
    $deadline = [DateTime]::UtcNow.AddSeconds(30)
    do {
        $progress = Call-Api Get "/orders/$OrderNo/refund" $touristHeaders
        if ($progress.latest.status -ceq $Expected) { return $progress.latest }
        if ($progress.latest.status -in @('SUCCEEDED','FAILED','REJECTED')) { break }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "订单 $OrderNo 的申请状态为 $($progress.latest.status)，预期 $Expected。请检查测试后端的退款扫描与失败注入配置。"
}

function Read-Case($Case) {
    $no = $Case.orderNo
    $order = Call-Api Get "/orders/$no" $touristHeaders
    $issuance = Call-Api Get "/orders/$no/issuance" $touristHeaders
    $session = Call-Api Get "/sessions/$($order.sessionCode)"
    $Case.status = $order.status
    $Case.useState = $order.useState
    $Case.tickets = @($issuance.tickets | Select-Object ordinal,ticketCode,status)
    $Case.quota = $session.quota
}

$adminHeaders = Login $AdminCredential '/admin'
if ($Phase -eq 'Prepare') {
    if (Test-Path -LiteralPath $path) { throw "夹具 $RunId 已存在，请使用新的 RunId。" }
    $record = [ordered]@{ runId=$RunId; profile='test'; groups=[ordered]@{} }
    foreach ($kind in @('normal','frozen','voided','failed')) {
        $paid = & (Join-Path $PSScriptRoot 'New-PaidOrderFixture.ps1') -TouristCredential $TouristCredential -Port $Port
        $record.groups[$kind] = @{
            orderNo=$paid.OrderNo; sessionCode=$paid.SessionCode; startsAt=$paid.Tickets[0].startsAt
        }
    }
    $touristHeaders = Login $TouristCredential ''
    foreach ($kind in @('frozen','voided','failed')) {
        $case = $record.groups[$kind]
        $application = Call-Api Post "/orders/$($case.orderNo)/refund-applications" $touristHeaders @{
            requestId = "m22-handoff-$RunId-apply-$kind"
            reason = 'M2.3 核销验收样例'
        }
        $case.refundNo = $application.refundNo
    }
    $record | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath $path -Encoding utf8
    Approve-Refund $record.groups.voided.refundNo 'approve-voided'
    $record.groups.voided.refund = (Read-Refund $record.groups.voided.orderNo 'SUCCEEDED').refund
} else {
    $record = Get-Content -LiteralPath $path -Raw | ConvertFrom-Json -AsHashtable
    $touristHeaders = Login $TouristCredential ''
    Approve-Refund $record.groups.failed.refundNo 'approve-failed'
    $record.groups.failed.failure = (Read-Refund $record.groups.failed.orderNo 'FAILED').processing
}

foreach ($case in $record.groups.Values) { Read-Case $case }
$record | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath $path -Encoding utf8
[pscustomobject]@{ RunId=$RunId; Evidence=(Resolve-Path -LiteralPath $path).Path; Groups=$record.groups }
