#requires -Version 5.1
[CmdletBinding()]
param(
    [string]$SessionCode = 'M31-AM-001',
    [string]$Output
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

# Keep this file pure ASCII: names of the Chinese project folders are built from
# code points so Windows PowerShell 5.1 never has to parse non-ASCII bytes.
$draftName = (@([char]0x8349, [char]0x7A3F) -join '')
$evidenceName = (@([char]0x9A8C, [char]0x6536, [char]0x8BC1, [char]0x636E) -join '')
$ledgerName = 'M31' + (@([char]0x8DE8, [char]0x65E5, [char]0x8D26, [char]0x672C) -join '') + '.json'

$projectRoot = Split-Path -Parent $PSScriptRoot
if (!$Output) {
    $Output = Join-Path $projectRoot ("docs/M3.1/" + $evidenceName + "/" + $ledgerName)
}
$Output = [IO.Path]::GetFullPath($Output)

$previousEncoding = [Console]::OutputEncoding
try {
    [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
} catch {
    # Console encoding is best effort; JSON is still written as UTF-8 below.
}

$environmentCode = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'Local-Environment.ps1'),
    (New-Object System.Text.UTF8Encoding($false)))
Invoke-Expression $environmentCode
$db = Get-TicketBookingDatabaseSettings -Profile test -Port 18080
$dbUser = $db.TICKET_DB_USER
$mysql = (Get-Command 'mysql.exe' -ErrorAction Stop).Source
$escapedSession = $SessionCode.Replace("'", "''")

function Invoke-M31QueryRows([string]$Sql) {
    $lines = Invoke-TicketBookingWithEnvironment -Settings @{ MYSQL_PWD = $db.TICKET_DB_PASSWORD } -Action {
        $clientArgs = @(
            '--protocol=TCP', '-h', '127.0.0.1', '-P', '3306',
            '-u', $dbUser, '--database=ticket_booking_m31',
            '--batch', '--raw', '--skip-column-names', '--default-character-set=utf8mb4',
            "--execute=$Sql"
        )
        $result = & $mysql @clientArgs 2>&1
        if ($LASTEXITCODE -ne 0) {
            throw ("MySQL query failed: " + (($result | ForEach-Object { "$_" }) -join ' '))
        }
        return @($result)
    }
    $rows = New-Object System.Collections.ArrayList
    foreach ($line in @($lines)) {
        if ($null -ne $line -and "$line".Trim().Length -gt 0) {
            [void]$rows.Add(("$line" | ConvertFrom-Json))
        }
    }
    return @($rows)
}

function Invoke-M31QuerySingle([string]$Sql) {
    $rows = @(Invoke-M31QueryRows $Sql)
    if ($rows.Count -ne 1) {
        throw ("Expected exactly one row, got " + $rows.Count)
    }
    return $rows[0]
}

function Format-Beijing([string]$Column) {
    return "CONCAT(DATE_FORMAT(DATE_ADD($Column, INTERVAL 8 HOUR), '%Y-%m-%dT%H:%i:%s'), '+08:00')"
}

function Format-Utc([string]$Column) {
    return "DATE_FORMAT($Column, '%Y-%m-%dT%H:%i:%s.%fZ')"
}

# ---------- session + quota ledger ----------

$info = Invoke-M31QuerySingle @"
SELECT JSON_OBJECT(
  'sessionCode', s.code,
  'attractionCode', a.code,
  'attractionName', a.name,
  'startsAt', DATE_FORMAT(s.starts_at, '%Y-%m-%dT%H:%i:%s+08:00'),
  'endsAt', DATE_FORMAT(s.ends_at, '%Y-%m-%dT%H:%i:%s+08:00'),
  'salesCutoffAt', DATE_FORMAT(s.sales_cutoff_at, '%Y-%m-%dT%H:%i:%s+08:00'),
  'capacity', s.capacity,
  'available', s.available_count,
  'reserved', s.reserved_count,
  'sold', s.sold_count)
FROM visit_sessions s JOIN attractions a ON a.id = s.attraction_id
WHERE s.code = '$escapedSession'
"@
if ($null -eq $info) {
    throw "Session $SessionCode not found in ticket_booking_m31. Run scripts/Verify-M31CrossDay.ps1 first."
}

$quotaEvents = Invoke-M31QueryRows @"
SELECT JSON_OBJECT(
  'eventKind', e.event_kind,
  'capacity', e.capacity,
  'available', e.capacity - e.reserved_count - e.sold_count,
  'reserved', e.reserved_count,
  'sold', e.sold_count,
  'orderNo', o.order_no,
  'commandId', e.command_id,
  'actorRef', e.actor_ref,
  'reason', e.reason,
  'occurredAtUtc', $(Format-Utc 'e.occurred_at_utc'),
  'occurredAtBeijing', $(Format-Beijing 'e.occurred_at_utc'))
FROM session_quota_events e
LEFT JOIN ticket_orders o ON o.id = e.order_id
JOIN visit_sessions s ON s.id = e.session_id
WHERE s.code = '$escapedSession'
ORDER BY e.occurred_at_utc, e.id
"@
$index = 0
foreach ($event in $quotaEvents) {
    $index++
    $event | Add-Member -NotePropertyName seq -NotePropertyValue $index -Force
}

# ---------- orders / tickets / redemptions / transitions ----------

$orders = Invoke-M31QueryRows @"
SELECT JSON_OBJECT(
  'orderNo', o.order_no,
  'status', o.status,
  'quantity', o.quantity,
  'totalPriceFen', o.total_price_fen,
  'createdAtBeijing', $(Format-Beijing 'o.created_at_utc'),
  'payDeadlineAtBeijing', $(Format-Beijing 'o.pay_deadline_at_utc'),
  'closedAtBeijing', $(Format-Beijing 'o.closed_at_utc'),
  'closeReason', o.close_reason,
  'refundedAtBeijing', $(Format-Beijing 'o.refunded_at_utc'),
  'paymentNo', p.payment_no,
  'paymentAmountFen', p.amount_fen,
  'paidAtBeijing', $(Format-Beijing 'p.paid_at_utc'),
  'refundRequestNo', r.refund_no,
  'refundRequestStatus', r.status,
  'refundAttemptNo', r.attempt_no,
  'refundTxnNo', x.refund_no,
  'refundAmountFen', x.amount_fen,
  'refundTicketCount', x.ticket_count,
  'refundTxnAtBeijing', $(Format-Beijing 'x.refunded_at_utc'))
FROM ticket_orders o
JOIN visit_sessions s ON s.id = o.session_id
LEFT JOIN mock_payments p ON p.order_id = o.id
LEFT JOIN refund_requests r ON r.order_id = o.id
LEFT JOIN refund_transactions x ON x.order_id = o.id
WHERE s.code = '$escapedSession'
ORDER BY o.id
"@

$tickets = Invoke-M31QueryRows @"
SELECT JSON_OBJECT(
  'ticketCode', t.ticket_code,
  'orderNo', o.order_no,
  'ordinal', t.ordinal,
  'status', t.status,
  'issuedAtBeijing', $(Format-Beijing 't.issued_at_utc'),
  'events', (
    SELECT JSON_ARRAYAGG(JSON_OBJECT(
      'eventKind', ev.event_kind,
      'occurredAtBeijing', $(Format-Beijing 'ev.occurred_at_utc')))
    FROM electronic_ticket_events ev WHERE ev.ticket_id = t.id),
  'redemptionNo', d.redemption_no,
  'requestId', d.request_id,
  'redeemedAtBeijing', $(Format-Beijing 'd.redeemed_at_utc'),
  'recordedAtBeijing', $(Format-Beijing 'd.recorded_at_utc'),
  'usedCount', d.used_count,
  'ticketCount', d.ticket_count)
FROM electronic_tickets t
JOIN ticket_orders o ON o.id = t.order_id
JOIN visit_sessions s ON s.id = o.session_id
LEFT JOIN ticket_redemptions d ON d.ticket_id = t.id
WHERE s.code = '$escapedSession'
ORDER BY t.id
"@

$redemptions = Invoke-M31QueryRows @"
SELECT JSON_OBJECT(
  'redemptionNo', d.redemption_no,
  'ticketCode', t.ticket_code,
  'orderNo', o.order_no,
  'checkerUsername', c.username,
  'attractionCode', a.code,
  'requestId', d.request_id,
  'redeemedAtBeijing', $(Format-Beijing 'd.redeemed_at_utc'),
  'recordedAtBeijing', $(Format-Beijing 'd.recorded_at_utc'),
  'usedCount', d.used_count,
  'ticketCount', d.ticket_count)
FROM ticket_redemptions d
JOIN electronic_tickets t ON t.id = d.ticket_id
JOIN ticket_orders o ON o.id = t.order_id
JOIN visit_sessions s ON s.id = o.session_id
JOIN accounts c ON c.id = d.checker_account_id
JOIN attractions a ON a.id = d.attraction_id
WHERE s.code = '$escapedSession'
ORDER BY d.id
"@

$transitions = Invoke-M31QueryRows @"
SELECT JSON_OBJECT(
  'orderNo', o.order_no,
  'seqNo', tr.seq_no,
  'eventKind', tr.event_kind,
  'fromStatus', tr.from_status,
  'toStatus', tr.to_status,
  'occurredAtBeijing', $(Format-Beijing 'tr.occurred_at_utc'),
  'occurredAtUtc', $(Format-Utc 'tr.occurred_at_utc'),
  'recordedAtBeijing', $(Format-Beijing 'tr.recorded_at_utc'),
  'actorRef', tr.actor_ref,
  'requestId', tr.request_id,
  'sourceRef', tr.source_ref,
  'reason', tr.reason)
FROM order_state_transitions tr
JOIN ticket_orders o ON o.id = tr.order_id
JOIN visit_sessions s ON s.id = o.session_id
WHERE s.code = '$escapedSession'
ORDER BY o.id, tr.seq_no
"@

# ---------- three date calibers ----------

$date2 = [datetime]::ParseExact($info.startsAt.Substring(0, 10), 'yyyy-MM-dd', $null)
$date1 = $date2.AddDays(-1)
$date3 = $date2.AddDays(1)

function Get-UtcBoundary([datetime]$BeijingDate) {
    return $BeijingDate.AddHours(-8).ToString('yyyy-MM-dd HH:mm:ss')
}

$d1From = Get-UtcBoundary $date1
$d1To = Get-UtcBoundary $date2
$d2From = $d1To
$d2To = Get-UtcBoundary $date3

function Get-TransactionDay([string]$Label, [string]$FromUtc, [string]$ToUtc) {
    $row = Invoke-M31QuerySingle @"
SELECT JSON_OBJECT(
  'businessDate', '$Label',
  'windowUtc', '[$FromUtc, $ToUtc)',
  'paidFen', (SELECT COALESCE(SUM(p.amount_fen), 0) FROM mock_payments p
              JOIN ticket_orders o ON o.id = p.order_id JOIN visit_sessions s ON s.id = o.session_id
              WHERE s.code = '$escapedSession' AND p.paid_at_utc >= '$FromUtc' AND p.paid_at_utc < '$ToUtc'),
  'refundFen', (SELECT COALESCE(SUM(x.amount_fen), 0) FROM refund_transactions x
                JOIN ticket_orders o ON o.id = x.order_id JOIN visit_sessions s ON s.id = o.session_id
                WHERE s.code = '$escapedSession' AND x.refunded_at_utc >= '$FromUtc' AND x.refunded_at_utc < '$ToUtc'),
  'orders', (SELECT COUNT(*) FROM ticket_orders o JOIN visit_sessions s ON s.id = o.session_id
             WHERE s.code = '$escapedSession' AND o.created_at_utc >= '$FromUtc' AND o.created_at_utc < '$ToUtc'),
  'payments', (SELECT COUNT(*) FROM mock_payments p JOIN ticket_orders o ON o.id = p.order_id
               JOIN visit_sessions s ON s.id = o.session_id
               WHERE s.code = '$escapedSession' AND p.paid_at_utc >= '$FromUtc' AND p.paid_at_utc < '$ToUtc'),
  'issued', (SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
             JOIN visit_sessions s ON s.id = o.session_id
             WHERE s.code = '$escapedSession' AND t.issued_at_utc >= '$FromUtc' AND t.issued_at_utc < '$ToUtc'),
  'refundTickets', (SELECT COALESCE(SUM(x.ticket_count), 0) FROM refund_transactions x
                    JOIN ticket_orders o ON o.id = x.order_id JOIN visit_sessions s ON s.id = o.session_id
                    WHERE s.code = '$escapedSession' AND x.refunded_at_utc >= '$FromUtc' AND x.refunded_at_utc < '$ToUtc'),
  'redemptions', (SELECT COUNT(*) FROM ticket_redemptions d
                  JOIN electronic_tickets t ON t.id = d.ticket_id
                  JOIN ticket_orders o ON o.id = t.order_id JOIN visit_sessions s ON s.id = o.session_id
                  WHERE s.code = '$escapedSession' AND d.redeemed_at_utc >= '$FromUtc' AND d.redeemed_at_utc < '$ToUtc'))
"@
    $row | Add-Member -NotePropertyName netFen -NotePropertyValue ([long]$row.paidFen - [long]$row.refundFen) -Force
    return $row
}

$transactionD1 = Get-TransactionDay $date1.ToString('yyyy-MM-dd') $d1From $d1To
$transactionD2 = Get-TransactionDay $date2.ToString('yyyy-MM-dd') $d2From $d2To

$asOfD3Beijing = $date3.ToString('yyyy-MM-dd') + ' 00:00:00'
$asOfD3Utc = Get-UtcBoundary $date3
$playDay = Invoke-M31QuerySingle @"
SELECT JSON_OBJECT(
  'playDate', '$($date2.ToString('yyyy-MM-dd'))',
  'asOfBeijing', '$asOfD3Beijing',
  'paidFen', (SELECT COALESCE(SUM(p.amount_fen), 0) FROM mock_payments p
              JOIN ticket_orders o ON o.id = p.order_id JOIN visit_sessions s ON s.id = o.session_id
              WHERE s.code = '$escapedSession'),
  'refundFen', (SELECT COALESCE(SUM(x.amount_fen), 0) FROM refund_transactions x
                JOIN ticket_orders o ON o.id = x.order_id JOIN visit_sessions s ON s.id = o.session_id
                WHERE s.code = '$escapedSession'),
  'issued', (SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
             JOIN visit_sessions s ON s.id = o.session_id WHERE s.code = '$escapedSession'),
  'voidedTickets', (SELECT COALESCE(SUM(x.ticket_count), 0) FROM refund_transactions x
                    JOIN ticket_orders o ON o.id = x.order_id JOIN visit_sessions s ON s.id = o.session_id
                    WHERE s.code = '$escapedSession'),
  'redemptions', (SELECT COUNT(*) FROM ticket_redemptions d
                  JOIN electronic_tickets t ON t.id = d.ticket_id
                  JOIN ticket_orders o ON o.id = t.order_id JOIN visit_sessions s ON s.id = o.session_id
                  WHERE s.code = '$escapedSession'),
  'expiredUnused', (SELECT COUNT(*) FROM electronic_tickets t
                    JOIN ticket_orders o ON o.id = t.order_id JOIN visit_sessions s ON s.id = o.session_id
                    WHERE s.code = '$escapedSession' AND t.status = 'UNUSED'
                      AND o.ends_at <= '$asOfD3Beijing' AND t.issued_at_utc < '$asOfD3Utc'),
  'capacity', s.capacity,
  'available', s.available_count,
  'reserved', s.reserved_count,
  'sold', s.sold_count)
FROM visit_sessions s WHERE s.code = '$escapedSession'
"@
$playDay | Add-Member -NotePropertyName netFen -NotePropertyValue ([long]$playDay.paidFen - [long]$playDay.refundFen) -Force

function Get-AsOf([string]$CutoffBeijing, [string]$CutoffUtc, [string]$Label) {
    $row = Invoke-M31QuerySingle @"
SELECT JSON_OBJECT(
  'label', '$Label',
  'cutoffExclusive', '$CutoffBeijing',
  'capacity', (SELECT e.capacity FROM session_quota_events e
               JOIN visit_sessions s ON s.id = e.session_id
               WHERE s.code = '$escapedSession' AND e.occurred_at_utc < '$CutoffUtc'
               ORDER BY e.occurred_at_utc DESC, e.id DESC LIMIT 1),
  'reserved', (SELECT e.reserved_count FROM session_quota_events e
               JOIN visit_sessions s ON s.id = e.session_id
               WHERE s.code = '$escapedSession' AND e.occurred_at_utc < '$CutoffUtc'
               ORDER BY e.occurred_at_utc DESC, e.id DESC LIMIT 1),
  'sold', (SELECT e.sold_count FROM session_quota_events e
           JOIN visit_sessions s ON s.id = e.session_id
           WHERE s.code = '$escapedSession' AND e.occurred_at_utc < '$CutoffUtc'
           ORDER BY e.occurred_at_utc DESC, e.id DESC LIMIT 1),
  'available', (
      SELECT (e.capacity - e.reserved_count - e.sold_count) FROM session_quota_events e
      JOIN visit_sessions s ON s.id = e.session_id
      WHERE s.code = '$escapedSession' AND e.occurred_at_utc < '$CutoffUtc'
      ORDER BY e.occurred_at_utc DESC, e.id DESC LIMIT 1),
  'orderCount', (SELECT COUNT(*) FROM ticket_orders o JOIN visit_sessions s ON s.id = o.session_id
                 WHERE s.code = '$escapedSession' AND o.created_at_utc < '$CutoffUtc'),
  'orderStatuses', (
      SELECT GROUP_CONCAT(CONCAT(order_no, ':', status) ORDER BY id)
      FROM (
        SELECT o.id, o.order_no,
               COALESCE((SELECT t.to_status FROM order_state_transitions t
                         WHERE t.order_id = o.id AND t.occurred_at_utc < '$CutoffUtc'
                         ORDER BY t.occurred_at_utc DESC, t.seq_no DESC LIMIT 1), o.status) status
        FROM ticket_orders o JOIN visit_sessions s ON s.id = o.session_id
        WHERE s.code = '$escapedSession' AND o.created_at_utc < '$CutoffUtc') derived),
  'issued', (SELECT COUNT(*) FROM electronic_tickets t JOIN ticket_orders o ON o.id = t.order_id
             JOIN visit_sessions s ON s.id = o.session_id
             WHERE s.code = '$escapedSession' AND t.issued_at_utc < '$CutoffUtc'),
  'voided', (SELECT COALESCE(SUM(x.ticket_count), 0) FROM refund_transactions x
             JOIN ticket_orders o ON o.id = x.order_id JOIN visit_sessions s ON s.id = o.session_id
             WHERE s.code = '$escapedSession' AND x.refunded_at_utc < '$CutoffUtc'),
  'redeemed', (SELECT COUNT(*) FROM ticket_redemptions d
               JOIN electronic_tickets t ON t.id = d.ticket_id
               JOIN ticket_orders o ON o.id = t.order_id JOIN visit_sessions s ON s.id = o.session_id
               WHERE s.code = '$escapedSession' AND d.redeemed_at_utc < '$CutoffUtc'),
  'expiredUnused', (SELECT COUNT(*) FROM electronic_tickets t
                    JOIN ticket_orders o ON o.id = t.order_id JOIN visit_sessions s ON s.id = o.session_id
                    WHERE s.code = '$escapedSession' AND t.issued_at_utc < '$CutoffUtc'
                      AND o.ends_at <= '$CutoffBeijing'
                      AND NOT EXISTS (SELECT 1 FROM refund_transactions x
                                      WHERE x.order_id = o.id AND x.refunded_at_utc < '$CutoffUtc')
                      AND NOT EXISTS (SELECT 1 FROM ticket_redemptions d
                                      WHERE d.ticket_id = t.id AND d.redeemed_at_utc < '$CutoffUtc')))
"@
    $unused = [int]$row.issued - [int]$row.voided - [int]$row.redeemed
    $row | Add-Member -NotePropertyName unused -NotePropertyValue $unused -Force
    return $row
}

$asOfD1End = Get-AsOf ($date2.ToString('yyyy-MM-dd') + 'T00:00:00+08:00') $d1To 'D1 end'
$asOfD2End = Get-AsOf ($date3.ToString('yyyy-MM-dd') + 'T00:00:00+08:00') $d2To 'D2 end'

# ---------- assemble + write ----------

$ledger = [ordered]@{
    generatedAt = (Get-Date).ToString('o')
    database = 'ticket_booking_m31'
    session = $info
    quotaEvents = @($quotaEvents)
    orders = @($orders)
    tickets = @($tickets)
    redemptions = @($redemptions)
    orderStateTransitions = @($transitions)
    summaries = [ordered]@{
        transactionDays = @($transactionD1, $transactionD2)
        playDay = $playDay
        asOf = @($asOfD1End, $asOfD2End)
    }
}

$outputDirectory = Split-Path -Parent $Output
if (!(Test-Path -LiteralPath $outputDirectory)) {
    [void][IO.Directory]::CreateDirectory($outputDirectory)
}
$jsonText = $ledger | ConvertTo-Json -Depth 12
[IO.File]::WriteAllText($Output, $jsonText, (New-Object System.Text.UTF8Encoding($false)))

Write-Host ''
Write-Host '===== M31 cross-day ledger ====='
Write-Host ("Session      : " + $info.sessionCode + "  attraction=" + $info.attractionCode + "  " + $info.startsAt + " .. " + $info.endsAt)
Write-Host ("Quota now    : capacity=" + $info.capacity + " available=" + $info.available + " reserved=" + $info.reserved + " sold=" + $info.sold)
Write-Host ("Quota events : " + @($quotaEvents).Count)
foreach ($event in $quotaEvents) {
    Write-Host ("  " + $event.seq + ". " + $event.eventKind.PadRight(18) + " " + $event.capacity + "/" + $event.available + "/" + $event.reserved + "/" + $event.sold + "  order=" + $event.orderNo)
}
Write-Host 'Orders:'
foreach ($order in $orders) {
    Write-Host ("  " + $order.orderNo + "  " + $order.status + "  total=" + $order.totalPriceFen + "  pay=" + $order.paymentNo + "  refund=" + $order.refundTxnNo)
}
Write-Host 'Tickets:'
foreach ($ticket in $tickets) {
    Write-Host ("  " + $ticket.ticketCode + "  " + $ticket.status + "  order=" + $ticket.orderNo + "  redemption=" + $ticket.redemptionNo)
}
Write-Host 'Transaction days:'
foreach ($day in @($transactionD1, $transactionD2)) {
    Write-Host ("  " + $day.businessDate + "  paid=" + $day.paidFen + " refund=" + $day.refundFen + " net=" + $day.netFen + " orders=" + $day.orders + " payments=" + $day.payments + " issued=" + $day.issued + " refundTickets=" + $day.refundTickets + " redemptions=" + $day.redemptions)
}
Write-Host ("Play day " + $playDay.playDate + ": paid=" + $playDay.paidFen + " refund=" + $playDay.refundFen + " net=" + $playDay.netFen + " issued=" + $playDay.issued + " voided=" + $playDay.voidedTickets + " sold=" + $playDay.sold + " redemptions=" + $playDay.redemptions + " expiredUnused=" + $playDay.expiredUnused)
foreach ($asOf in @($asOfD1End, $asOfD2End)) {
    Write-Host ("As of " + $asOf.label + " (" + $asOf.cutoffExclusive + "): " + $asOf.capacity + "/" + $asOf.available + "/" + $asOf.reserved + "/" + $asOf.sold + " orders=" + $asOf.orderCount + " [" + $asOf.orderStatuses + "] issued=" + $asOf.issued + " voided=" + $asOf.voided + " redeemed=" + $asOf.redeemed + " unused=" + $asOf.unused + " expiredUnused=" + $asOf.expiredUnused)
}
Write-Host ("Transitions  : " + @($transitions).Count)
Write-Host ("Ledger JSON  : " + $Output)
[Console]::OutputEncoding = $previousEncoding
