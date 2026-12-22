#requires -Version 7.2
# Run with pwsh -File. This Windows smoke test provisions only a fresh loopback instance.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$MySqlBin,
    [Parameter(Mandatory)][string]$JarPath,
    [switch]$CalendarExample,
    [string]$PreviousJarPath,
    [string]$RunRoot,
    [string]$JavaHome=$env:JAVA_HOME
)
$ErrorActionPreference='Stop'
$bin=(Resolve-Path -LiteralPath $MySqlBin).Path
$jar=(Resolve-Path -LiteralPath $JarPath).Path
$firstJar=if ($PreviousJarPath) { (Resolve-Path -LiteralPath $PreviousJarPath).Path } else { $jar }
$root=(Resolve-Path "$PSScriptRoot/../..").Path
$java=(Resolve-Path "$JavaHome/bin/java.exe").Path
$opts=@('--no-defaults','-h127.0.0.1','-P33571','-uroot')
function Invoke-M51Sql($sql) {
    $sql | & "$bin/mysql.exe" @opts --default-character-set=utf8mb4 -N -B
    if ($LASTEXITCODE) { throw 'SQL 执行失败' }
}
function Invoke-M51Request($path,$token,$body,$expect=200,$method='POST'){
 $params=@{Uri="http://127.0.0.1:18084/api/v1$path";SkipHttpErrorCheck=$true;StatusCodeVariable='status'}
 if($token){$params.Headers=@{Authorization="Bearer $token"}}
 if($body){$params.Method=$method;$params.ContentType='application/json';$params.Body=ConvertTo-Json $body -Compress}
 $res=Invoke-RestMethod @params
 if($status -ne $expect){throw "$path $status $($res.code) expected $expect"}
 return $res
}
$seed="$root/scripts/test/New-M5DemoData.ps1"
$argsDemo=@{Database='m5demoqa01';Port=33571;Batch='QA01';Mysql="$bin/mysql.exe"}
function Assert-M51Counts($expected) {
    $counts = Invoke-M51Sql "use m5demoqa01;select concat_ws(',',available_count,reserved_count,sold_count,(select count(*) from mock_payments),(select count(*) from electronic_tickets)) from visit_sessions where code='M5-QA01-O-BUY';"
    if ($counts -ne $expected) { throw "票额或凭证不符 $counts / $expected" }
    "available,reserved,sold,payments,tickets=$counts"
}
function Measure-Sample {Invoke-M51Sql 'use m5demoqa01;select (select count(*) from attractions),(select count(*) from visit_sessions),(select count(*) from session_ticket_types),(select count(*) from session_quota_events),(select count(*) from m5_demo_batches);'}

function Test-M51Port($port,$processId) {
    $owners=@(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue)
    return $owners.Count -eq 1 -and $owners[0].OwningProcess -eq $processId -and $owners[0].LocalAddress -eq '127.0.0.1'
}

if ([Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners().Port -match '^(33571|18084)$') {
    throw '33571 或 18084 已被占用，请保留已有服务'
}
$phase=if ($CalendarExample) { 'M5.2' } else { 'M5.1' }
if (!$RunRoot) { $RunRoot="$root/草稿/$phase" }
[void][IO.Directory]::CreateDirectory([IO.Path]::GetFullPath($RunRoot))
$run=New-Item -ItemType Directory "$RunRoot/verify-$(Get-Date -Format yyyyMMdd-HHmmssfff)"
$env:TICKET_MEDIA_ROOT="$run/media"
if ($CalendarExample) { $argsDemo.CalendarExample=$true }
$run.FullName
$data=New-Item -ItemType Directory "$run/data"
Push-Location $data.FullName
try {
    & "$bin/mysqld.exe" --no-defaults --initialize-insecure --datadir=. --console *> ../init.log
    if ($LASTEXITCODE) { throw 'MySQL 初始化失败' }
} finally { Pop-Location }
$dbArgs='--no-defaults --standalone --console --datadir=. --pid-file=run.pid --port=33571 --bind-address=127.0.0.1 --mysqlx=OFF --skip-log-bin'
$db=Start-Process "$bin/mysqld.exe" -WorkingDirectory $data.FullName -ArgumentList $dbArgs -WindowStyle Hidden -PassThru -RedirectStandardError "$run/mysql.log"
try {
    for ($i=0;$i -lt 40 -and !(Test-Path "$data/run.pid") -and !$db.HasExited;$i++) { Start-Sleep -Milliseconds 500 }
    $owner=[int](Get-Content "$data/run.pid")
    if ($db.HasExited -or !(Test-M51Port 33571 $owner)) { throw 'MySQL 归属核验失败' }
    $env:TICKET_DB_PASSWORD=[guid]::NewGuid().ToString('N')
    $env:TICKET_DB_USER='it'
    Invoke-M51Sql "create user 'it'@'127.0.0.1' identified by '$env:TICKET_DB_PASSWORD';create database m5demoqa01 character set utf8mb4;grant all on m5demoqa01.* to 'it'@'127.0.0.1';"
    $env:TICKET_DB_URL='jdbc:mysql://127.0.0.1:33571/m5demoqa01'
    $env:TICKET_ADMIN_USERNAME='m51admin'
    $env:TICKET_ADMIN_PASSWORD='Aa1!'+[guid]::NewGuid().ToString('N')
    $env:SPRING_PROFILES_ACTIVE='local'
    $env:SERVER_PORT='18084'
    $env:SERVER_ADDRESS='127.0.0.1'
    foreach ($round in 1,2) {
        $env:TICKETING_OFFER_REQUIRED=($round -eq 2).ToString()
        $artifact=if ($round -eq 1) { $firstJar } else { $jar }
        $app=Start-Process $java -WorkingDirectory $run.FullName -ArgumentList "-Duser.timezone=Asia/Shanghai -jar `"$artifact`"" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$run/http$round.log" -RedirectStandardError "$run/err$round.log"
        try {
            $ok=$false
            for ($i=0;$i -lt 60 -and !$app.HasExited;$i++) {
                try {
                    $health=Invoke-RestMethod 'http://127.0.0.1:18084/actuator/health' -TimeoutSec 2 -NoProxy
                    if ($health.status -eq 'UP') { $ok=$true; break }
                } catch { Start-Sleep -Milliseconds 500 }
            }
            if (!$ok -or !(Test-M51Port 18084 $app.Id)) { throw '后端健康或进程归属核验失败' }
            if($round -eq 1){
                Invoke-M51Sql ("use m5demoqa01;`n"+(Get-Content "$root/scripts/test/Initialize-M5Demo.sql" -Raw))
                $before=Measure-Sample
                $p=& $seed @argsDemo
                "preview=$before after=$(Measure-Sample) slots=$($p.Slots)"
                if($before -ne (Measure-Sample) -or $p.Slots -ne 60){throw 'preview'}
                $actual=& $seed @argsDemo -Apply -Digest $p.Digest
                "added=$($actual.Added) counts=$(Measure-Sample)"
                if($actual.Added -ne '5,60,60,120'){throw 'apply'}
                $again=& $seed @argsDemo -Apply -Digest $p.Digest
                if($again.Added -ne '0,0,0,0'){throw 'replay'}
                "replay=$($again.Added)"
                $baseline=Measure-Sample
                foreach($case in 'digest','scenario','database','marker'){
                    $bad=$argsDemo.Clone()
                    if($case -eq 'database'){$bad.Database='ticket_booking_test'}
                    if($case -eq 'marker'){
                        Invoke-M51Sql "create database m5demofake;grant all on m5demofake.* to 'it'@'127.0.0.1';"
                        $bad.Database='m5demofake'
                    }
                    if($case -eq 'scenario'){$bad.Scenario='Live'}
                    $failed=$false
                    try {
                        if($case -eq 'digest'){ & $seed @bad -Apply -Digest 'bad' |Out-Null }
                        else { & $seed @bad 2>$null |Out-Null }
                    } catch { $failed=$true }
                    if(!$failed -or (Measure-Sample) -ne $baseline){throw "误用检查失败 $case"}
                    "refused=$case"
                }
                $session=Invoke-M51Request '/sessions/M5-QA01-O-BUY'
                $sold=Invoke-M51Request '/sessions/M5-QA01-X-SOLD'
                $closed=Invoke-M51Request '/sessions/M5-QA01-X-CLOSED'
                if (!$session.canBook -or $sold.bookReason -ne 'QUOTA_INSUFFICIENT' -or $closed.bookReason -ne 'SALES_CLOSED') {
                    throw '可售、无余票或停售样本的判定错误'
                }
                'bookable / QUOTA_INSUFFICIENT / SALES_CLOSED verified'
                Assert-M51Counts "6,0,0,0,0"
                $creds=@{username='buyerM51';password=$env:TICKET_ADMIN_PASSWORD}
                $other=@{username='otherM51';password=$env:TICKET_ADMIN_PASSWORD}
                foreach($user in $creds,$other){Invoke-M51Request /auth/register $null $user 201|Out-Null}
                $a=(Invoke-M51Request /auth/login $null $creds).token
                $c=(Invoke-M51Request /auth/login $null $other).token
                $order=@{sessionCode='M5-QA01-O-BUY';ticketTypeCode='ADULT';quantity=2;requestId='first'}
                $no=(Invoke-M51Request /orders $a $order 201).orderNo
                $b=(Invoke-M51Request /auth/login $null $creds).token
                $list=Invoke-M51Request /orders $b
                if($a -eq $b -or $list.items[0].orderNo -ne $no -or $list.items[0].totalPriceFen -ne 16000 -or (ConvertTo-Json $list -Depth 8) -match 'ticketCode|token'){throw 'B'}
                if((Invoke-M51Request "/orders/$no" $b).totalPriceFen -ne 16000){throw "B detail"}
                if((Invoke-M51Request /orders $a $order).orderNo -ne $no){throw 'replay'}
                if((Invoke-M51Request /orders $c).items.Count){throw 'C'}
                foreach($path in "/orders/$no","/orders/$no/issuance","/orders/$no/refund",'/orders/by-request/first'){Invoke-M51Request $path $c $null 404|Out-Null}
                "A 201 B 200 A replay 200 C 404x4 $no"
                Assert-M51Counts "4,2,0,0,0"
                $payment=Invoke-M51Request "/orders/$no/mock-payment" $b @{amountFen=16000;requestId='pay'}
                $issued=Invoke-M51Request "/orders/$no/issuance" $a
                if($issued.tickets.Count -ne 2 -or $issued.tickets[0].ticketCode -eq $issued.tickets[1].ticketCode -or !$payment.tickets[0].canDisplayCode){throw 'issuance'}
                Invoke-M51Request /auth/logout $a @{} 204|Out-Null
                Invoke-M51Request /orders $a $null 401|Out-Null
                Invoke-M51Request /orders $b|Out-Null
                Assert-M51Counts "4,0,2,1,2"
            }else{
                $b=(Invoke-M51Request /auth/login $null $creds).token
                if((Invoke-M51Request /orders $b $order).orderNo -ne $no){throw 'strict replay'}
                $order.requestId='strict'
                if((Invoke-M51Request /orders $b $order 400).code -ne 'OFFER_REQUIRED'){throw 'strict'}
                $order.expectedUnitPriceFen=8000
                $order.expectedPolicyCode='FULL_REFUND_BEFORE_START'
                Invoke-M51Request /orders $b $order 201|Out-Null
                Invoke-M51Request "/orders/$no/refund-applications" $b @{reason='演示退票';requestId='refund'} 201|Out-Null
                $again=& $seed @argsDemo -Apply -Digest $p.Digest
                if($again.Added -ne '0,0,0,0'){throw 'replay after sale'}
                "strict+refund replay=$($again.Added)"
                $argsDemo.Remove('CalendarExample')
                $argsDemo.Batch='QA02'
                $p2=& $seed @argsDemo -Scenario Order
                $snap=ConvertTo-Json -Compress -Depth 5 -InputObject ([ordered]@{slots=$p2.Manifest;ADULT=8000;STUDENT=5000;policy='FULL_REFUND_BEFORE_START'})
                Invoke-M51Sql "use m5demoqa01;insert into m5_demo_batches values ('QA02','Order','$($p2.Anchor)','$($p2.Digest)','$snap',utc_timestamp(6));insert into attractions(code,name) values ('M5-QA02-O','购票景区 QA02');"
                $resume=& $seed @argsDemo -Scenario Order -Apply -Digest $p2.Digest
                if($resume.Added -ne '0,1,1,2'){throw 'resume failed'}
                "resume=$($resume.Added)"
                Invoke-M51Sql "use m5demoqa01;update attractions set name='管理员修改' where code='M5-QA02-O'"
                $rejected=$false
                try{& $seed @argsDemo -Scenario Order -Apply -Digest $p2.Digest|Out-Null}catch{if($_ -match '对象冲突'){$rejected=$true}}
                if(!$rejected){throw 'conflict not rejected'}
                'conflict rejected'
                Assert-M51Counts "2,2,2,1,2"
                $state=Invoke-M51Sql "use m5demoqa01;select concat_ws(',',count(*),sum(success),max(cast(version as unsigned)),(select count(*) from attractions a left join attraction_controls c on a.id=c.attraction_id where c.attraction_id is null)) from flyway_schema_history;"
                if ($state -notin '24,24,18,0','25,25,19,0','26,26,20,0','27,27,21,0','28,28,22,0','29,29,23,0') { throw "迁移或控制行不完整 $state" }
                "migrations,success,version,missing=$state"
                if ($CalendarExample) {
                    if ($state -eq '24,24,18,0') { throw 'M5.2 缺少 V19 或 local 种子' }
                    & "$PSScriptRoot/Check-M52Calendar.ps1"
                }
            }
        } finally {
            if (!$app.HasExited) { $app.Kill($true); [void]$app.WaitForExit(10000) }
        }
    }
} finally {
    if (!$db.HasExited -and $owner -and (Test-M51Port 33571 $owner)) {
        & "$bin/mysqladmin.exe" @opts shutdown
        [void]$db.WaitForExit(10000)
    }
    if (!$db.HasExited) { $db.Kill($true); [void]$db.WaitForExit(10000) }
}
'PASS M5.1 HTTP, restart and sample recovery'
