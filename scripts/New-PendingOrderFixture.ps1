#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [PSCredential]$TouristCredential,

    [ValidateRange(1, 65535)]
    [int]$Port = 18081
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Local-Environment.ps1')

$api = "http://127.0.0.1:$Port/api/v1"
$touristName = $TouristCredential.UserName
$touristPassword = $TouristCredential.GetNetworkCredential().Password
if ($touristName -notmatch '^[A-Za-z0-9_]{4,24}$' -or $touristPassword.Length -lt 8 -or $touristPassword.Length -gt 128) {
    throw '请输入测试游客账号。用户名为 4 至 24 位字母、数字或下划线，密码为 8 至 128 位。'
}
Invoke-RestMethod -Uri "$api/sessions/DEMO-AM-001" -NoProxy -TimeoutSec 5 | Out-Null

$run = [guid]::NewGuid().ToString('N').Substring(0, 10)
$sessionCode = "M1-FIXTURE-$run".ToUpperInvariant()
$settings = Get-TicketBookingDatabaseSettings -Profile test -Port $Port
$settings['MYSQL_PWD'] = $settings['TICKET_DB_PASSWORD']
$mysql = (Get-Command 'mysql.exe' -ErrorAction Stop).Source

function Invoke-FixtureQuery([string]$Sql) {
    Invoke-TicketBookingWithEnvironment -Settings $settings -Action {
        $result = $Sql | & $mysql --protocol=TCP -h 127.0.0.1 -P 3306 -u $env:TICKET_DB_USER --database=ticket_booking_test --default-character-set=utf8mb4 --batch --skip-column-names --raw
        if ($LASTEXITCODE -ne 0) { throw '测试库中的样例数据操作失败。' }
        $result
    }
}

Invoke-FixtureQuery @"
START TRANSACTION;
INSERT INTO attractions (code, name) VALUES ('$sessionCode', '模拟支付验收景点');
SET @attraction_id = LAST_INSERT_ID();
SET @now_bjt = UTC_TIMESTAMP(6) + INTERVAL 8 HOUR;
INSERT INTO visit_sessions (code, attraction_id, starts_at, ends_at, sales_cutoff_at, capacity)
VALUES ('$sessionCode', @attraction_id, @now_bjt + INTERVAL 2 DAY, @now_bjt + INTERVAL 50 HOUR, @now_bjt + INTERVAL 47 HOUR, 6);
SET @session_id = LAST_INSERT_ID();
INSERT INTO session_quota_events (session_id, event_kind, occurred_at_utc, capacity, reserved_count, sold_count, actor_ref)
VALUES (@session_id, 'CREATED', UTC_TIMESTAMP(6), 6, 0, 0, 'payment-fixture');
INSERT INTO session_ticket_types (session_id, code, name, unit_price_fen, refund_rule)
VALUES (@session_id, 'ADULT', '普通票', 8000, '场次开始前且整单未核销，可申请整单退票');
COMMIT;
"@

$before = Invoke-RestMethod -Uri "$api/sessions/$sessionCode" -NoProxy -TimeoutSec 5
if ($before.code -cne $sessionCode -or $before.quota.available -ne 6) {
    throw '当前后端没有读到刚创建的独立测试场次。请检查是否按 test 配置启动。'
}

$credentials = @{
    username = $touristName
    password = $touristPassword
} | ConvertTo-Json -Compress
$http = @{ Method = 'Post'; ContentType = 'application/json'; NoProxy = $true; TimeoutSec = 10 }
$registration = Invoke-WebRequest @http -Uri "$api/auth/register" -Body $credentials -SkipHttpErrorCheck
if ($registration.StatusCode -ne 201 -and ($registration.StatusCode -ne 409 -or
        ($registration.Content | ConvertFrom-Json).code -cne 'USERNAME_TAKEN')) {
    throw "测试游客注册失败。HTTP $($registration.StatusCode)"
}
$auth = Invoke-RestMethod @http -Uri "$api/auth/login" -Body $credentials
$requestId = "pay-fixture-$run"
$request = @{ sessionCode = $sessionCode; ticketTypeCode = 'ADULT'; quantity = 2; requestId = $requestId } | ConvertTo-Json -Compress
$headers = @{ Authorization = "Bearer $($auth.token)" }
$order = Invoke-RestMethod @http -Uri "$api/orders" -Headers $headers -Body $request
$recovered = Invoke-RestMethod -Uri "$api/orders/by-request/$requestId" -Headers $headers -NoProxy -TimeoutSec 5
$after = Invoke-RestMethod -Uri "$api/sessions/$sessionCode" -NoProxy -TimeoutSec 5

if ($order.orderNo -cne $recovered.orderNo -or $order.orderNo -cnotmatch '^TB-[A-F0-9]{32}$' -or
    $order.status -cne 'PENDING_PAYMENT' -or $order.totalPriceFen -ne 16000 -or
    $after.quota.available -ne 4 -or $after.quota.reserved -ne 2 -or $after.quota.sold -ne 0) {
    throw '独立待支付样例的订单、金额或余额校验未通过。'
}

$event = Invoke-FixtureQuery @"
SELECT JSON_OBJECT('eventId', e.id, 'kind', e.event_kind, 'reserved', e.reserved_count)
FROM session_quota_events e JOIN ticket_orders o ON o.id = e.order_id
WHERE o.order_no = '$($order.orderNo)' AND o.request_id = '$requestId' AND e.event_kind = 'ORDER_RESERVED';
"@ | ConvertFrom-Json

if (@($event).Count -ne 1 -or $event.reserved -ne 2) { throw '未找到唯一本单预留事件。' }
Invoke-RestMethod @http -Uri "$api/auth/logout" -Headers $headers | Out-Null

[pscustomobject]@{
    OrderNo = $order.orderNo
    RequestId = $requestId
    SessionCode = $sessionCode
    Quantity = $order.quantity
    TotalPriceFen = $order.totalPriceFen
    PayDeadlineAt = $order.payDeadlineAt
    QuotaBeforeOrder = $before.quota
    QuotaBeforePayment = $after.quota
    ReservationEvent = $event
}
