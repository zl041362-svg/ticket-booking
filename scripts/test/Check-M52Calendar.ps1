# Invoked only by Verify-M51.ps1 -CalendarExample inside its isolated demo instance.
$ErrorActionPreference='Stop'
if (!$CalendarExample -or $round -ne 2 -or !(Test-M51Port 33571 $owner) -or !(Test-M51Port 18084 $app.Id)) {
    throw '请通过 Verify-M51.ps1 -CalendarExample 运行'
}
$day=Invoke-M51Sql "use m5demoqa01;select date(starts_at) from visit_sessions where code='M5-QA01-A-1-9';"
function Assert-CalendarSample([int]$count,[int]$price) {
    # Both slots in this fixture are before cutoff, have no restrictions and two valid ticket types.
    $actual=Invoke-M51Sql @"
use m5demoqa01;
select concat_ws(',',sum(q.qty),min(q.price)) from (
 select s.id,s.capacity-s.reserved_count-s.sold_count qty,min(t.unit_price_fen) price
 from visit_sessions s join session_ticket_types t on s.id=t.session_id
 where s.code in ('M5-QA01-A-1-9','M5-QA01-A-1-14') and s.available_count>0 group by s.id
) q;
"@
    $item=(Invoke-M51Request "/attractions/availability?date=$day").items | Where-Object code -eq 'M5-QA01-A'
    $date=(Invoke-M51Request "/attractions/M5-QA01-A/calendar?month=$($day.Substring(0,7))").days | Where-Object date -eq $day
    if ($actual -ne "$count,$price" -or "$($item.available),$($item.minPriceFen)" -ne $actual -or
        "$($date.available),$($date.minPriceFen)" -ne $actual -or $date.sessions.Count -ne 2) {
        throw "日历、查票接口与专库期望不一致 $day $actual"
    }
    "PASS M5.2 SQL, availability and calendar $day available=$count minPriceFen=$price"
}
Assert-CalendarSample 10 5000
$purchase=@{sessionCode='M5-QA01-A-1-9'; ticketTypeCode='STUDENT'; quantity=7; requestId='m52-over'
    expectedUnitPriceFen=5000; expectedPolicyCode='FULL_REFUND_BEFORE_START'}
if ((Invoke-M51Request /orders $b $purchase 409).code -ne 'QUOTA_INSUFFICIENT') { throw '未拒绝超额' }
$purchase.quantity=6
$purchase.requestId='m52-buy'
$number=(Invoke-M51Request /orders $b $purchase 201).orderNo
$paid=Invoke-M51Request "/orders/$number/mock-payment" $b @{amountFen=30000;requestId='m52-pay'}
if ($paid.tickets.Count -ne 6) { throw '出票张数不符' }
Assert-CalendarSample 4 7000
