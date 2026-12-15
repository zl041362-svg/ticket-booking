#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [PSCredential]$TouristCredential,

    [ValidateRange(1, 65535)]
    [int]$Port = 18081
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../Local-Environment.ps1')
$fixture = & (Join-Path $PSScriptRoot 'New-PendingOrderFixture.ps1') -TouristCredential $TouristCredential -Port $Port
$api = "http://127.0.0.1:$Port/api/v1"
$http = @{ Method = 'Post'; ContentType = 'application/json'; NoProxy = $true; TimeoutSec = 10 }
$credentials = @{
    username = $TouristCredential.UserName
    password = $TouristCredential.GetNetworkCredential().Password
} | ConvertTo-Json -Compress
$auth = Invoke-RestMethod @http -Uri "$api/auth/login" -Body $credentials
$headers = @{ Authorization = "Bearer $($auth.token)" }
$requestId = "m12-fixture-$([guid]::NewGuid().ToString('N'))"
$request = @{ requestId = $requestId; amountFen = $fixture.TotalPriceFen } | ConvertTo-Json -Compress
$orderUri = "$api/orders/$($fixture.OrderNo)"
try {
    $paid = Invoke-RestMethod @http -Uri "$orderUri/mock-payment" -Body $request -Headers $headers
    $replay = Invoke-RestMethod @http -Uri "$orderUri/mock-payment" -Body $request -Headers $headers
    $retrieved = Invoke-RestMethod -Uri "$orderUri/issuance" -Headers $headers -NoProxy -TimeoutSec 5
    $order = Invoke-RestMethod -Uri $orderUri -Headers $headers -NoProxy -TimeoutSec 5
    $session = Invoke-RestMethod -Uri "$api/sessions/$($fixture.SessionCode)" -NoProxy -TimeoutSec 5
} finally {
    Invoke-RestMethod @http -Uri "$api/auth/logout" -Headers $headers | Out-Null
}

$original = $paid | ConvertTo-Json -Depth 8 -Compress
if (($replay | ConvertTo-Json -Depth 8 -Compress) -cne $original -or
    ($retrieved | ConvertTo-Json -Depth 8 -Compress) -cne $original) {
    throw '支付重放或出票读回与首次支付不一致。'
}
$codes = @($paid.tickets.ticketCode | Select-Object -Unique)
if ($paid.orderNo -cne $fixture.OrderNo -or $paid.issuedTicketCount -ne 2 -or $codes.Count -ne 2 -or
    @($codes | Where-Object { $_ -cnotmatch '^ET-[A-F0-9]{32}$' }).Count -ne 0 -or
    $paid.payment.status -cne 'SUCCEEDED' -or $paid.payment.amountFen -ne 16000 -or $order.status -cne 'PAID' -or
    $session.quota.available -ne 4 -or $session.quota.reserved -ne 0 -or $session.quota.sold -ne 2) {
    throw '支付、出票或余额与独立样例不符。'
}

$settings = Get-TicketBookingDatabaseSettings -Profile test -Port $Port
$settings['MYSQL_PWD'] = $settings['TICKET_DB_PASSWORD']
$counts = Invoke-TicketBookingWithEnvironment -Settings $settings -Action {
    $orderNo = $fixture.OrderNo
    $sql = @"
SELECT JSON_OBJECT(
  'payments', (SELECT COUNT(*) FROM mock_payments WHERE order_id = o.id),
  'tickets', (SELECT COUNT(*) FROM electronic_tickets WHERE order_id = o.id),
  'paidQuotaEvents', (SELECT COUNT(*) FROM session_quota_events WHERE order_id = o.id AND event_kind = 'ORDER_PAID'),
  'issuanceEvents', (SELECT COUNT(*) FROM electronic_ticket_events e JOIN electronic_tickets t ON t.id = e.ticket_id
                     WHERE t.order_id = o.id AND e.event_kind = 'ISSUED')
) FROM ticket_orders o WHERE o.order_no = '$orderNo';
"@
    $result = $sql | & (Get-TicketBookingMysqlClient) --protocol=TCP -h 127.0.0.1 -P 3306 -u $env:TICKET_DB_USER --database=ticket_booking_test --batch --skip-column-names --raw
    if ($LASTEXITCODE -ne 0) { throw '测试库支付流水核对失败。' }
    $result | ConvertFrom-Json
}
if ($counts.payments -ne 1 -or $counts.tickets -ne 2 -or $counts.paidQuotaEvents -ne 1 -or $counts.issuanceEvents -ne 2) {
    throw '支付或出票流水数量异常。'
}

[pscustomobject]@{
    OrderNo = $fixture.OrderNo
    SessionCode = $fixture.SessionCode
    PaymentRequestId = $requestId
    Payment = $paid.payment
    Tickets = $paid.tickets
    QuotaBeforePayment = $fixture.QuotaBeforePayment
    QuotaAfterPayment = $session.quota
    VerifiedCounts = $counts
}
