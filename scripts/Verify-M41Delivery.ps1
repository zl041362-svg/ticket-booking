#requires -Version 7.0

[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$AutomatorModule,
    [Parameter(Mandatory)][string]$PlaywrightModule,
    [string]$MiniEndpoint = 'ws://127.0.0.1:9424',
    [string]$Java = 'C:/AboutPATH/jdk-17/bin/java.exe'
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
. (Join-Path $repo 'scripts/Local-Environment.ps1')

$mysqlHome = Join-Path $env:LOCALAPPDATA 'TicketBooking/mysql84'
$mysqlRunner = Join-Path $mysqlHome 'mysql84.ps1'
$mysql = (Get-Command mysql.exe).Source
$root = Import-Clixml (Join-Path $mysqlHome 'credentials-root.xml')
$node = (Get-Command node.exe).Source
$jar = Join-Path $repo '草稿/server-build/ticket-booking-server-0.1.0-SNAPSHOT.jar'
$vite = Join-Path $repo 'admin-web/node_modules/vite/bin/vite.js'
$ports = @(18084, 4178)
if (Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | Where-Object LocalPort -In $ports) {
    throw '验收端口已占用。'
}
foreach ($path in @($jar, $vite)) {
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) { throw "未找到构建文件 $path" }
}

$run = [guid]::NewGuid().ToString('N').Substring(0, 12)
$schema = "ticketm41delivery$run"
$dbUser = "m41d_$run"
$dbAccount = "'$dbUser'@'127.0.0.1'"
$dbPassword = [guid]::NewGuid().ToString('N')
$adminJson = @{username = 'm4_smoke_admin'; password = [guid]::NewGuid().ToString('N')}
$visitorJson = @{username = 'm4_smoke_visitor'; password = [guid]::NewGuid().ToString('N')}
$logs = Join-Path $repo "草稿/M4.1/Delivery-$run"
[void][IO.Directory]::CreateDirectory($logs)
$server = 'http://127.0.0.1:18084'
$preview = 'http://127.0.0.1:4178'
$originalMysqlListener = Get-NetTCPConnection -LocalPort 3306 -State Listen -ErrorAction SilentlyContinue
$createdSchema = $false
$createdUser = $false
$startedMysql = $false
Write-Host "M4.1 交付复验目录 $logs"
$rest = @{NoProxy = $true; TimeoutSec = 8}

function Invoke-AdminSql([string]$Sql) {
    Invoke-TicketBookingWithEnvironment -Settings @{MYSQL_PWD = $root.GetNetworkCredential().Password} -Action {
        $rows = $Sql | & $mysql --protocol=TCP -h 127.0.0.1 -P 3306 -u $root.UserName --batch --skip-column-names --raw
        if ($LASTEXITCODE) { throw 'MySQL 管理查询失败。' }
        $rows
    }
}

function Start-CheckedProcess([string]$File, [string]$Arguments, [string]$Directory, [string]$Label, [int]$Port) {
    $options = @{
        FilePath = $File
        ArgumentList = $Arguments
        WorkingDirectory = $Directory
        WindowStyle = 'Hidden'
        RedirectStandardOutput = Join-Path $logs "$Label.log"
        RedirectStandardError = Join-Path $logs "$Label-error.log"
    }
    $process = Start-Process @options -PassThru
    $deadline = (Get-Date).AddSeconds(55)
    try {
        do {
            if ($process.HasExited) { throw "进程提前退出，请查看 $logs" }
            if (Get-NetTCPConnection -State Listen -LocalPort $Port -OwningProcess $process.Id -ErrorAction SilentlyContinue) {
                return $process
            }
            Start-Sleep -Milliseconds 350
        } while ((Get-Date) -lt $deadline)
        throw "端口 $Port 超时，请查看 $logs"
    } catch {
        Stop-CheckedProcess $process
        throw
    }
}

function Stop-CheckedProcess([Diagnostics.Process]$Process) {
    if ($null -ne $Process -and !$Process.HasExited) {
        Stop-Process -InputObject $Process
        if (!$Process.WaitForExit(10000)) { throw "进程 $($Process.Id) 仍在运行" }
    }
}

function Send-Json([string]$Uri, [hashtable]$Body, [hashtable]$Headers = @{}) {
    Invoke-RestMethod @rest -Method Post -Uri $Uri -ContentType 'application/json' -Headers $Headers -Body ($Body | ConvertTo-Json -Compress)
}


function Read-Expiry([string]$Order) {
    if ($Order -cnotmatch '^TB-[A-F0-9]{32}$') { throw '无效的验收订单号。' }
    Invoke-AdminSql @"
SELECT JSON_OBJECT(
    'orderNo', o.order_no, 'status', o.status, 'reason', o.close_reason,
    'deadlineUtc', o.pay_deadline_at_utc, 'observedUtc', UTC_TIMESTAMP(6), 'closedAtUtc', o.closed_at_utc,
    'isDue', UTC_TIMESTAMP(6) >= o.pay_deadline_at_utc,
    'capacity', s.capacity, 'available', s.available_count, 'reserved', s.reserved_count, 'sold', s.sold_count,
    'payments', (SELECT COUNT(*) FROM $schema.mock_payments p WHERE p.order_id = o.id),
    'tickets', (SELECT COUNT(*) FROM $schema.electronic_tickets t WHERE t.order_id = o.id),
    'releaseCount', (SELECT COUNT(*) FROM $schema.session_quota_events e WHERE e.order_id = o.id AND e.event_kind = 'ORDER_CLOSED'),
    'releaseId', (SELECT MAX(e.id) FROM $schema.session_quota_events e WHERE e.order_id = o.id AND e.event_kind = 'ORDER_CLOSED'),
    'timeoutTransitions', (SELECT COUNT(*) FROM $schema.order_state_transitions h WHERE h.order_id = o.id AND h.event_kind = 'ORDER_TIMEOUT_CLOSED')
)
FROM $schema.ticket_orders o JOIN $schema.visit_sessions s ON s.id = o.session_id
WHERE o.order_no = '$Order';
"@ | ConvertFrom-Json -DateKind String
}

function Read-SeedAndHistory {
    Invoke-AdminSql @"
SELECT JSON_OBJECT(
 'versions', (SELECT GROUP_CONCAT(version ORDER BY installed_rank) FROM $schema.flyway_schema_history WHERE version IS NOT NULL AND success = 1),
 'repeatableSeeds', (SELECT COUNT(*) FROM $schema.flyway_schema_history WHERE version IS NULL AND success = 1),
 'failedMigrations', (SELECT COUNT(*) FROM $schema.flyway_schema_history WHERE success = 0),
 'attractions', (SELECT COUNT(*) FROM $schema.attractions),
 'sessions', (SELECT COUNT(*) FROM $schema.visit_sessions),
 'ticketTypes', (SELECT COUNT(*) FROM $schema.session_ticket_types),
 'creationEvents', (SELECT COUNT(*) FROM $schema.session_quota_events WHERE event_kind = 'CREATED'),
 'reportGateRows', (SELECT COUNT(*) FROM $schema.report_write_gate)
);
"@ | ConvertFrom-Json
}

try {
    if (!$originalMysqlListener) {
        $startedMysql = $true
        & $mysqlRunner -Action start -Profile root | Out-Null
    }
    $dbVersion = Invoke-AdminSql 'SELECT VERSION();'
    if ($dbVersion -notmatch '^8\.4\.') { throw 'MySQL 版本不符。' }
    Invoke-AdminSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;" | Out-Null
    $createdSchema = $true
    Invoke-AdminSql "CREATE USER $dbAccount IDENTIFIED BY '$dbPassword';" | Out-Null
    $createdUser = $true
    Invoke-AdminSql "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER, INDEX, REFERENCES ON $schema.* TO $dbAccount;" | Out-Null
    $initialTables = [int](Invoke-AdminSql "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$schema';")
    if ($initialTables) { throw '验收数据库必须是空库。' }

    $settings = @{
        TICKET_DB_URL = "jdbc:mysql://127.0.0.1:3306/$schema"
        TICKET_DB_USER = $dbUser
        TICKET_DB_PASSWORD = $dbPassword
        TICKET_ADMIN_USERNAME = $adminJson.username
        TICKET_ADMIN_PASSWORD = $adminJson.password
        SPRING_PROFILES_ACTIVE = 'local'
        SERVER_ADDRESS = '127.0.0.1'
        SERVER_PORT = '18084'
        TICKET_API_ORIGIN = $server
    }
    $data = Invoke-TicketBookingWithEnvironment -Settings $settings -Action {
        $front = $null
        try {
            $front = Start-CheckedProcess $node ('"' + $vite + '" preview --port 4178 --strictPort') (Join-Path $repo 'admin-web') 'vite' 4178
            $page = Invoke-WebRequest @rest "$preview/"
            if ($page.StatusCode -ne 200 -or $page.Content -notmatch 'type="module"') { throw '网页构建入口未就绪。' }
            $asset = [regex]::Match($page.Content, 'src="(/[^"]+\.js)"').Groups[1].Value
            if (!$asset -or (Invoke-WebRequest @rest "$preview$asset").StatusCode -ne 200) { throw '网页构建资源未就绪。' }

            $before = $null
            $placed = $null
            $summary = $null
            $expiry = [ordered]@{}
            foreach ($phase in @('initial', 'restart')) {

                if ($phase -eq 'restart') {
                    if (Get-Process -Id $initialPid -ErrorAction SilentlyContinue) { throw '首个后端进程仍在运行。' }
                    if (Get-NetTCPConnection -State Listen -LocalPort 18084 -ErrorAction SilentlyContinue) {
                        throw '后端端口在停机期间仍在监听。'
                    }
                    $expiry.pidBefore = $initialPid
                    $expiry.stoppedUtc = [DateTime]::UtcNow.ToString('o')
                    $expiry.original = Read-Expiry $pending.orderNo
                    if ($expiry.original.status -cne 'PENDING_PAYMENT' -or $expiry.original.isDue -ne 0 -or
                        $expiry.original.reserved -ne 2 -or $expiry.original.releaseCount -ne 0) {
                        throw '停机时待支付样本初态不符。'
                    }
                    Invoke-AdminSql "UPDATE $schema.ticket_orders SET pay_deadline_at_utc = UTC_TIMESTAMP(6) + INTERVAL 3 SECOND WHERE order_no = '$($pending.orderNo)' AND status = 'PENDING_PAYMENT';" | Out-Null
                    $expiry.fixtureDeadline = Read-Expiry $pending.orderNo
                    if ($expiry.fixtureDeadline.isDue -ne 0) { throw '夹具应在停机后才到期。' }
                    $limit = [DateTime]::UtcNow.AddSeconds(10)
                    do {
                        Start-Sleep -Milliseconds 250
                        $expiry.overdueWhileStopped = Read-Expiry $pending.orderNo
                    } until ($expiry.overdueWhileStopped.isDue -eq 1 -or [DateTime]::UtcNow -gt $limit)
                    if ($expiry.overdueWhileStopped.isDue -ne 1 -or $expiry.overdueWhileStopped.status -cne 'PENDING_PAYMENT' -or
                        $expiry.overdueWhileStopped.reserved -ne 2 -or $expiry.overdueWhileStopped.releaseCount -ne 0) {
                        throw '停机跨过截止时刻后的数据库状态异常。'
                    }
                    $expiry.portAbsentBeforeRestart = !(Get-NetTCPConnection -State Listen -LocalPort 18084 -ErrorAction SilentlyContinue)
                    if (!$expiry.portAbsentBeforeRestart) { throw '数据库复核后发现后端端口仍占用。' }
                }
                $app = $null
                try {
                    $app = Start-CheckedProcess $java ('-jar "' + $jar + '"') $repo $phase 18084
                    if ((Invoke-RestMethod @rest "$server/actuator/health").status -ne 'UP') { throw '后端健康检查失败。' }
                    $session = Invoke-RestMethod @rest "$preview/api/v1/sessions/DEMO-AM-001"
                    if ($session.code -cne 'DEMO-AM-001' -or $session.quota.capacity -ne 6) { throw '代理未读到空库演示场次。' }
                    $admin = Send-Json "$preview/api/v1/admin/auth/login" $adminJson
                    $adminHeaders = @{Authorization = "Bearer $($admin.token)"}
                    $seed = Read-SeedAndHistory
                    if ($seed.versions -cne ((1..16) -join ',') -or $seed.repeatableSeeds -ne 5 -or $seed.failedMigrations -ne 0 -or $seed.reportGateRows -ne 1) {
                        throw "迁移或本地种子不符。$($seed | ConvertTo-Json -Compress)"
                    }

                    if ($phase -eq 'initial') {
                        $before = $seed
                        if ($session.quota.available -ne 6) { throw '空库期初余票不符。' }
                        Send-Json "$server/api/v1/auth/register" $visitorJson | Out-Null
                        $visitor = Send-Json "$server/api/v1/auth/login" $visitorJson
                        $visitorHeaders = @{Authorization = "Bearer $($visitor.token)"}
                        $placed = Send-Json "$server/api/v1/orders" @{
                            sessionCode = 'DEMO-AM-001'; ticketTypeCode = 'ADULT'; quantity = 2; requestId = "m4-reserve-$run"
                        } $visitorHeaders
                        if ($placed.status -ne 'PENDING_PAYMENT' -or $placed.totalPriceFen -ne 16000) {
                            throw '空库新单金额或预留状态不符。'
                        }
                        $issuance = Send-Json "$server/api/v1/orders/$($placed.orderNo)/mock-payment" @{
                            requestId = "m4-pay-$run"; amountFen = 16000
                        } $visitorHeaders
                        if ($issuance.issuedTicketCount -ne 2 -or @($issuance.tickets.ticketCode | Select-Object -Unique).Count -ne 2) {
                            throw '模拟支付未生成两张不同的票。'
                        }
                    } elseif (($before | ConvertTo-Json -Compress) -cne ($seed | ConvertTo-Json -Compress)) {
                        throw '重启前后迁移、种子或初始化流水发生变化。'
                    }

                    if ($phase -eq 'initial') {
                        $initialPid = $app.Id
                        $initialAtUtc = $app.StartTime.ToUniversalTime().ToString('o')
                        $pending = Send-Json "$server/api/v1/orders" @{
                            sessionCode = 'M21-QL-AM-001'; ticketTypeCode = 'ADULT'; quantity = 2; requestId = "m41-expire-$run"
                        } $visitorHeaders
                        if ($pending.status -cne 'PENDING_PAYMENT') { throw '未创建待支付样本。' }
                        Invoke-TicketBookingWithEnvironment -Settings @{
                            TICKET_M41_PAGES = (@{
                                automatorModule = $AutomatorModule; playwrightModule = $PlaywrightModule
                                miniEndpoint = $MiniEndpoint; webOrigin = $preview; outputDir = $logs
                                visitor = $visitorJson; admin = $adminJson; orderNo = $placed.orderNo
                            } | ConvertTo-Json -Compress -Depth 6)
                        } -Action {
                            & $node (Join-Path $repo 'scripts/Check-M41DeliveryPages.cjs') *> (Join-Path $logs 'pages.log')
                            if ($LASTEXITCODE) { throw "模拟器或网页查单失败，诊断见 $logs/pages.log。" }
                        }
                    } else {
                        if ($app.Id -eq $initialPid) { throw '重启后应得到新的进程。' }
                        $expiry.pidAfter = $app.Id
                        $expiry.startedAfterUtc = $app.StartTime.ToUniversalTime().ToString('o')
                        $limit = [DateTime]::UtcNow.AddSeconds(12)
                        do {
                            $expiry.after = Read-Expiry $pending.orderNo
                            if ($expiry.after.status -ceq 'CLOSED') { break }
                            Start-Sleep -Milliseconds 250
                        } while ([DateTime]::UtcNow -lt $limit)
                        if ($expiry.after.status -cne 'CLOSED' -or $expiry.after.reason -cne 'PAYMENT_TIMEOUT' -or
                            $expiry.after.releaseCount -ne 1 -or $expiry.after.timeoutTransitions -ne 1 -or
                            $expiry.after.payments -ne 0 -or $expiry.after.tickets -ne 0 -or
                            $expiry.after.capacity -ne 8 -or $expiry.after.available -ne 8 -or
                            $expiry.after.reserved -ne 0 -or $expiry.after.sold -ne 0) {
                            throw '实际重启后未正确释放一次。'
                        }
                        if ([DateTime]::SpecifyKind([DateTime]::Parse($expiry.after.closedAtUtc), [DateTimeKind]::Utc) -lt [DateTime]::Parse($expiry.startedAfterUtc).ToUniversalTime()) {
                            throw '补关时间早于新进程。'
                        }
                        Start-Sleep -Seconds 6
                        $expiry.afterNextScan = Read-Expiry $pending.orderNo
                        if ($expiry.afterNextScan.releaseCount -ne 1 -or $expiry.afterNextScan.timeoutTransitions -ne 1 -or
                            $expiry.afterNextScan.releaseId -ne $expiry.after.releaseId -or
                            $expiry.afterNextScan.status -cne 'CLOSED' -or $expiry.afterNextScan.available -ne 8 -or
                            $expiry.afterNextScan.reserved -ne 0 -or $expiry.afterNextScan.sold -ne 0) {
                            throw '再次扫描后释放流水或票额发生变化。'
                        }
                    }
                    $sameOrder = Invoke-RestMethod @rest "$preview/api/v1/admin/orders/$($placed.orderNo)" -Headers $adminHeaders
                    if ($sameOrder.orderNo -cne $placed.orderNo -or $sameOrder.status -ne 'PAID' -or $sameOrder.totalPriceFen -ne 16000) {
                        throw '网页代理后台同单核对失败。'
                    }
                    $businessDate = [DateTime]::UtcNow.AddHours(8).ToString('yyyy-MM-dd')
                    $report = Invoke-RestMethod @rest "$preview/api/v1/admin/reports?mode=TRADE&date=$businessDate&attractionCode=QINGLAN&sessionCode=DEMO-AM-001" -Headers $adminHeaders
                    if ($report.summary.netFen -ne 16000 -or $report.summary.paymentCount -ne 1 -or $report.summary.issued -ne 2 -or $placed.orderNo -cnotin $report.details.orderNo) {
                        throw '网页代理报表与空库新单不符。'
                    }
                    $balance = (Invoke-RestMethod @rest "$server/api/v1/sessions/DEMO-AM-001").quota
                    if ($balance.available -ne 4 -or $balance.reserved -ne 0 -or $balance.sold -ne 2) {
                        throw '模拟支付后余额不符。'
                    }
                    $summary = [ordered]@{
                        orderNo = $sameOrder.orderNo; status = $sameOrder.status; date = $businessDate
                        paidFen = $report.summary.paidFen; netFen = $report.summary.netFen; paymentCount = $report.summary.paymentCount
                        issued = $report.summary.issued; capacity = $balance.capacity; available = $balance.available
                        reserved = $balance.reserved; sold = $balance.sold
                    }
                } finally {
                    Stop-CheckedProcess $app
                }
            }
            [ordered]@{
                businessBaseline = (git -C $repo rev-parse 'm3.2-baseline^{commit}')
                executedHead = (git -C $repo rev-parse HEAD)
                initialProcessStartedUtc = $initialAtUtc
                actualRestartExpiry = $expiry
                mysqlVersion = $dbVersion
                tableCountBeforeStart = $initialTables
                migrationsAndSeeds = $before
                pageViaVitePreview = [int]$page.StatusCode
                verifiedLaunches = 2
                orderAndReportAfterRestart = $summary
            }
        } finally {
            Stop-CheckedProcess $front
        }
    }
} finally {
    try {
        if ($createdUser) { Invoke-AdminSql "DROP USER $dbAccount;" | Out-Null }
        if ($createdSchema) { Invoke-AdminSql "DROP DATABASE $schema;" | Out-Null }
    } finally {
        if ($startedMysql) { & $mysqlRunner -Action stop | Out-Null }
    }
}
if (Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | Where-Object LocalPort -In $ports) {
    throw '验收端口仍在监听。'
}
$data['temporaryDatabaseCleaned'] = $true
$data['mysqlWasAlreadyRunning'] = [bool]$originalMysqlListener
$data | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath (Join-Path $logs 'result.json') -Encoding utf8
$data | ConvertTo-Json -Depth 12
Write-Output "记录目录 $logs"
