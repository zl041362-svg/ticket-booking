#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateSet('Trial', 'Formal')][string]$Mode = 'Trial',
    [ValidateSet('query', 'booking')][string]$OnlyScenario,
    [int]$OnlyThreads,
    [int]$OnlyRepeat,
    [string]$Java = 'C:/AboutPATH/jdk-17/bin/java.exe',
    [string]$JMeter = 'C:/AboutPATH/apache-jmeter-5.6.3/bin/ApacheJMeter.jar',
    [string]$Python = 'C:/AboutPATH/aconda/python.exe',
    [string]$Jar,
    [string]$ExpectedJarSha256
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Local-Environment.ps1')
$repo = Split-Path -Parent $PSScriptRoot
$runner = Join-Path $PSScriptRoot 'm42/measure.py'
$protocolPath = Join-Path $PSScriptRoot 'm42/protocol.json'
$protocol = Get-Content -LiteralPath $protocolPath -Raw | ConvertFrom-Json
$settings = $protocol.($Mode.ToLowerInvariant())
$scenarios = @($protocol.scenarioOrder | Where-Object { !$OnlyScenario -or $_ -ceq $OnlyScenario })
$levels = @($settings.threads | Where-Object { !$OnlyThreads -or $_ -eq $OnlyThreads })
$repeats = @(1..$settings.repeats | Where-Object { !$OnlyRepeat -or $_ -eq $OnlyRepeat })
if (!$levels -or !$repeats) { throw 'Requested round is outside protocol.json.' }

if (!$Jar) { $Jar = Join-Path $repo '草稿/server-build/ticket-booking-server-0.1.0-SNAPSHOT.jar' }
$Jar = (Resolve-Path -LiteralPath $Jar).Path
$javaExe = (Get-Command $Java -ErrorAction Stop).Source
$pythonExe = (Get-Command $Python -ErrorAction Stop).Source
$jmeterJar = (Resolve-Path -LiteralPath $JMeter).Path
$jarHash = (Get-FileHash -LiteralPath $Jar).Hash
if ($ExpectedJarSha256 -and $jarHash -cne $ExpectedJarSha256.ToUpperInvariant()) {
    throw 'Backend jar hash does not match the requested fixed binary.'
}
$fixedVersion = git -C $repo rev-parse 'm4.1-baseline^{commit}'
if ($LASTEXITCODE -or !$fixedVersion) { throw 'Missing M4.1 baseline tag.' }
git -C $repo diff --quiet $fixedVersion -- server/src/main server/pom.xml package-lock.json
if ($LASTEXITCODE) { throw 'Backend source, migrations or dependency definitions differ from M4.1.' }
$head = git -C $repo rev-parse HEAD

$port = 18085
$origin = "http://127.0.0.1:$port"
if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) {
    throw "Port $port is already occupied."
}

$mysqlHome = Join-Path $env:LOCALAPPDATA 'TicketBooking/mysql84'
$mysqlRunner = Join-Path $mysqlHome 'mysql84.ps1'
$mysql = (Get-Command mysql.exe -ErrorAction Stop).Source
$root = Import-Clixml -LiteralPath (Join-Path $mysqlHome 'credentials-root.xml')
$batch = [guid]::NewGuid().ToString('N').Substring(0, 10)
$batchPath = Join-Path $repo "草稿/M4.2/$Mode-$batch"
[void][IO.Directory]::CreateDirectory($batchPath)
$user = "m42_$batch"
$dbPassword = [guid]::NewGuid().ToString('N')
$admin = @{username = 'm42_admin'; password = [guid]::NewGuid().ToString('N')}

function Invoke-AdminSql([string]$Sql) {
    Invoke-TicketBookingWithEnvironment -Settings @{MYSQL_PWD = $root.GetNetworkCredential().Password} -Action {
        $result = $Sql | & $mysql --protocol=TCP -h 127.0.0.1 -P 3306 -u $root.UserName --batch --skip-column-names --default-character-set=utf8mb4
        if ($LASTEXITCODE) { throw 'MySQL workspace statement failed.' }
        $result
    }
}

function Write-RunJson([string]$Path, $Value) {
    ConvertTo-Json -InputObject $Value -Depth 12 | Set-Content -LiteralPath $Path -Encoding utf8
}

function Send-Json([string]$Route, [hashtable]$Body, [string]$Token) {
    $options = @{
        NoProxy = $true; TimeoutSec = 10; Method = 'Post'; Uri = "$origin/api/v1$Route"
        ContentType = 'application/json'; Body = ($Body | ConvertTo-Json -Compress)
    }
    if ($Token) { $options.Headers = @{Authorization = "Bearer $Token"} }
    Invoke-RestMethod @options
}

function Read-State([string]$Schema) {
    $session = $protocol.bookingSession
    Invoke-AdminSql @"
SELECT JSON_OBJECT(
 'capacity', s.capacity, 'available', s.available_count, 'reserved', s.reserved_count, 'sold', s.sold_count,
 'orders', (SELECT COUNT(*) FROM $Schema.ticket_orders),
 'reservationEvents', (SELECT COUNT(*) FROM $Schema.session_quota_events WHERE event_kind = 'ORDER_RESERVED'),
 'accounts', (SELECT COUNT(*) FROM $Schema.accounts),
 'tourists', (SELECT COUNT(*) FROM $Schema.accounts WHERE role = 'TOURIST'),
 'tokenSessions', (SELECT COUNT(*) FROM $Schema.account_sessions),
 'attractions', (SELECT COUNT(*) FROM $Schema.attractions),
 'sessions', (SELECT COUNT(*) FROM $Schema.visit_sessions),
 'ticketTypes', (SELECT COUNT(*) FROM $Schema.session_ticket_types),
 'seedAndCreationQuotaEvents', (SELECT COUNT(*) FROM $Schema.session_quota_events WHERE event_kind = 'CREATED'),
 'migrations', (SELECT COUNT(*) FROM $Schema.flyway_schema_history WHERE version IS NOT NULL AND success = 1),
 'repeatableSeeds', (SELECT COUNT(*) FROM $Schema.flyway_schema_history WHERE version IS NULL AND success = 1),
 'failedMigrations', (SELECT COUNT(*) FROM $Schema.flyway_schema_history WHERE success = 0)
)
FROM $Schema.visit_sessions s WHERE s.code = '$session';
"@ | ConvertFrom-Json
}

function Wait-Server([Diagnostics.Process]$Process) {
    $deadline = [DateTime]::UtcNow.AddSeconds(40)
    do {
        if ($Process.HasExited) { throw "Backend stopped early with exit code $($Process.ExitCode)." }
        try {
            $health = Invoke-RestMethod -NoProxy -TimeoutSec 2 -Uri "$origin/actuator/health"
            if ($health.status -ceq 'UP' -and
                (Get-NetTCPConnection -LocalPort $port -OwningProcess $Process.Id -State Listen -ErrorAction SilentlyContinue)) {
                return
            }
        } catch {
            if ($Process.HasExited) { throw }
        }
        Start-Sleep -Milliseconds 300
    } while ([DateTime]::UtcNow -lt $deadline)
    throw 'Backend readiness check timed out.'
}

function Initialize-Workload {
    $token = (Send-Json '/admin/auth/login' $admin).token
    $visit = [DateTimeOffset]::UtcNow.ToOffset([TimeSpan]::FromHours(8)).Date.AddDays(14).AddHours(10)
    $starts = [DateTimeOffset]::new($visit, [TimeSpan]::FromHours(8))
    $session = $protocol.bookingSession
    Send-Json '/admin/sessions' @{
        sessionCode = $session; attractionCode = 'QINGLAN'; requestId = 'm42-session'
        startsAt = $starts.ToString('o'); endsAt = $starts.AddHours(1).ToString('o')
        salesCutoffAt = $starts.AddMinutes(-5).ToString('o')
        capacity = $protocol.bookingCapacity; reason = 'M4.2 independent fixture'
    } $token | Out-Null
    Send-Json "/admin/sessions/$session/ticket-types" @{
        requestId = 'm42-ticket'; code = $protocol.bookingTicketType
        name = '普通票'; unitPriceFen = $protocol.bookingUnitPriceFen
        refundRule = '场次开始前且整单未核销可申请整单退票'
    } $token | Out-Null
    foreach ($i in 1..$protocol.registeredTouristsPerRound) {
        $visitor = @{username = ('m42visitor{0:d2}' -f $i); password = [guid]::NewGuid().ToString('N')}
        Send-Json '/auth/register' $visitor | Out-Null
        $access = (Send-Json '/auth/login' $visitor).token
        if (!$access) { throw "Missing login token for visitor $i." }
        $access
    }
}

function Invoke-Round([string]$Scenario, [int]$Threads, [int]$Repeat, [int]$Ordinal) {
    $runId = "m42-$batch-$Scenario-$Threads-$Repeat"
    $schema = ('ticketm42{0}r{1}' -f $batch,$Ordinal)
    $roundDir = Join-Path $batchPath "$Scenario-t$Threads-r$Repeat"
    [void][IO.Directory]::CreateDirectory($roundDir)
    Write-Host "M4.2 $Mode $Scenario $Threads threads repeat $Repeat in $roundDir"
    $created = $false
    $app = $null
    try {
        Invoke-AdminSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;" | Out-Null
        $created = $true
        Invoke-AdminSql "GRANT ALL PRIVILEGES ON $schema.* TO '$user'@'127.0.0.1';" | Out-Null
        $empty = [int](Invoke-AdminSql "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$schema';")
        if ($empty) { throw 'A round must start with its own empty schema.' }
        $app = Invoke-TicketBookingWithEnvironment -Settings @{
            TICKET_DB_URL = "jdbc:mysql://127.0.0.1:3306/$schema"
            TICKET_DB_USER = $user
            TICKET_DB_PASSWORD = $dbPassword
            TICKET_ADMIN_USERNAME = $admin.username
            TICKET_ADMIN_PASSWORD = $admin.password
            SPRING_PROFILES_ACTIVE = 'local'
            SERVER_PORT = "$port"
            SERVER_ADDRESS = '127.0.0.1'
        } -Action {
            $processOptions = @{
                FilePath = $javaExe; ArgumentList = ('-Xms256m -Xmx768m -jar "{0}"' -f $Jar)
                WorkingDirectory = $repo; WindowStyle = 'Hidden'; PassThru = $true
                RedirectStandardOutput = Join-Path $roundDir 'server.log'
                RedirectStandardError = Join-Path $roundDir 'server-error.log'
            }
            Start-Process @processOptions
        }
        Wait-Server $app
        $tokens = @(Initialize-Workload)
        if ($tokens.Count -ne $protocol.registeredTouristsPerRound -or
            @($tokens | Select-Object -Unique).Count -ne $tokens.Count) { throw 'Pre-authenticated visitor fixture is incomplete.' }
        $initial = Read-State $schema
        if ($initial.capacity -ne $protocol.bookingCapacity -or $initial.available -ne $protocol.bookingCapacity -or
            $initial.orders -ne 0 -or $initial.reservationEvents -ne 0 -or $initial.migrations -ne 16 -or
            $initial.repeatableSeeds -ne 5 -or $initial.failedMigrations -ne 0 -or
            $initial.tourists -ne $protocol.registeredTouristsPerRound) {
            throw 'Booking initial quotas, login accounts or migrations differ from protocol.'
        }
        Write-RunJson (Join-Path $roundDir 'initial.json') $initial
        Write-RunJson (Join-Path $roundDir 'params.json') ([ordered]@{
            batch = $batch; mode = $Mode; repeat = $Repeat; testCodeHead = $head; baseline = $fixedVersion
            jarSha256 = $jarHash; mysqlVersion = $mysqlVersion; initialTables = $empty
            serverPid = $app.Id; mysqlPid = $mysqlPid; warmupSeconds = $settings.warmupSeconds
            sampleSeconds = $settings.sampleSeconds; tailSeconds = $protocol.tailSeconds
            jmeter = @{
                scenario = $Scenario; runId = $runId; port = $port; threads = $Threads; seed = $protocol.seed
                rampSeconds = $protocol.rampSeconds; thinkTimeMillis = $protocol.thinkTimeMillis
                durationSeconds = $settings.warmupSeconds + $settings.sampleSeconds + $protocol.tailSeconds
                querySessions = $protocol.querySessions -join ','
                bookingSession = $protocol.bookingSession; bookingTicketType = $protocol.bookingTicketType
                bookingQuantity = $protocol.bookingQuantity
                expectedTotalFen = $protocol.bookingUnitPriceFen * $protocol.bookingQuantity
            }
        })
        Invoke-TicketBookingWithEnvironment -Settings @{
            TICKET_M42_TOKENS = (ConvertTo-Json -InputObject $tokens -Compress)
        } -Action {
            & $pythonExe $runner drive $roundDir --java $javaExe --jmeter $jmeterJar
            if ($LASTEXITCODE) { throw 'JMeter did not complete. Raw logs retained.' }
        }
        Write-RunJson (Join-Path $roundDir 'after.json') (Read-State $schema)
        if ($Scenario -ceq 'booking') {
            $header = @('requestId','orderNo','status','quantity','reservationEvents') -join [char]9
            $target = Join-Path $roundDir 'booking-ledger.tsv'
            $header | Set-Content -LiteralPath $target -Encoding utf8
            Invoke-AdminSql @"
SELECT o.request_id, o.order_no, o.status, o.quantity, COUNT(e.id)
FROM $schema.ticket_orders o LEFT JOIN $schema.session_quota_events e
  ON e.order_id = o.id AND e.event_kind = 'ORDER_RESERVED'
GROUP BY o.id ORDER BY o.id;
"@ | Add-Content -LiteralPath $target -Encoding utf8
        }
        & $pythonExe $runner assess $roundDir
        if ($LASTEXITCODE) { throw 'Round failed the protocol. Retained original result and diagnostics.' }
    } catch {
        $_.ToString() | Set-Content -LiteralPath (Join-Path $roundDir 'failed.txt') -Encoding utf8
        throw
    } finally {
        if ($app -and !$app.HasExited) {
            Stop-Process -InputObject $app
            if (!$app.WaitForExit(10000)) { throw "Backend $($app.Id) did not stop." }
        }
        if ($created) {
            Invoke-AdminSql "REVOKE ALL PRIVILEGES ON $schema.* FROM '$user'@'127.0.0.1'; DROP DATABASE $schema;" | Out-Null
        }
    }
}

$startedMysql = $false
$createdUser = $false
Write-Host "M4.2 batch directory $batchPath"
try {
    if (!(Get-NetTCPConnection -State Listen -LocalPort 3306 -ErrorAction SilentlyContinue)) {
        & $mysqlRunner -Action start -Profile root | Out-Null
        $startedMysql = $true
    }
    $mysqlVersion = Invoke-AdminSql 'SELECT VERSION();'
    if ($mysqlVersion -notmatch '^8\.4\.') { throw "Unexpected MySQL version $mysqlVersion." }
    $mysqlPid = [int](Get-NetTCPConnection -State Listen -LocalPort 3306 | Select-Object -First 1 -ExpandProperty OwningProcess)
    Invoke-AdminSql "CREATE USER '$user'@'127.0.0.1' IDENTIFIED BY '$dbPassword';" | Out-Null
    $createdUser = $true
    Copy-Item -LiteralPath $protocolPath -Destination (Join-Path $batchPath 'protocol.json')
    $cpu = Get-CimInstance Win32_Processor | Select-Object Name,NumberOfCores,NumberOfLogicalProcessors
    $os = Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version,TotalVisibleMemorySize
    $mysqlSettings = Invoke-AdminSql @"
SELECT JSON_OBJECT('bufferPoolBytes', @@innodb_buffer_pool_size,
    'flushLogAtCommit', @@innodb_flush_log_at_trx_commit, 'binaryLog', @@log_bin,
    'syncBinlog', @@sync_binlog, 'maxConnections', @@max_connections,
    'transactionIsolation', @@transaction_isolation);
"@ | ConvertFrom-Json
    $volume = Get-Volume -DriveLetter (Get-Item -LiteralPath $repo).PSDrive.Name | Select-Object DriveLetter,FileSystem
    Write-RunJson (Join-Path $batchPath 'environment.json') @{
        batch = $batch; mode = $Mode; baseline = $fixedVersion; testCodeHead = $head
        java = (& $javaExe -version 2>&1 | Select-Object -First 1).ToString()
        cpu = $cpu; os = $os; mysql = $mysqlVersion; mysqlSettings = $mysqlSettings; jmeter = '5.6.3'
        fileSystemVolume = $volume; startedAt = (Get-Date -Format o); poolMaximumConnections = 5
        jmeterJarSha256 = (Get-FileHash -LiteralPath $jmeterJar).Hash
        jarSha256 = $jarHash; origin = $origin; dbOrigin = '127.0.0.1:3306'
        colocatedDriverApplicationAndDatabase = $true; appAndDriverHeap = '256m–768m'
        jmeterFilesSha256 = @(Get-ChildItem -LiteralPath (Split-Path -Parent $runner) -File |
            Where-Object Extension -in '.jmx','.groovy','.py','.json' |
            ForEach-Object { @{file = $_.Name; sha256 = (Get-FileHash -LiteralPath $_.FullName).Hash} })
    }
    $ordinal = 0
    foreach ($repeat in $repeats) {
        foreach ($threads in $levels) {
            foreach ($scenario in $scenarios) {
                Invoke-Round $scenario $threads $repeat (++$ordinal)
            }
        }
    }
    & $pythonExe $runner aggregate $batchPath
    if ($LASTEXITCODE) { throw 'M4.2 aggregate failed.' }
} finally {
    try {
        if ($createdUser) { Invoke-AdminSql "DROP USER '$user'@'127.0.0.1';" | Out-Null }
    } finally {
        if ($startedMysql) { & $mysqlRunner -Action stop | Out-Null }
    }
}
if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) {
    throw 'M4.2 backend port still listening.'
}
Write-Host "M4.2 complete $batchPath"
