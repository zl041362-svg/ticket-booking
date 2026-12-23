# M5.5 backend regression runner (PS 5.1 compatible, ASCII only).
# Place at <repo>/scripts/internal/test/m55. Starts a brand-new throw-away MySQL 8.4 on 127.0.0.1:3306 ONLY IF the port is
# free (existing tests hard-code 3306), creates the isolated databases the suite expects, runs `mvn verify` (or a
# single test class when -TestClass is given) from the repository's server module, then stops MySQL.
# MySQL data, logs and summary go to <RunRoot>/regression-<timestamp>, never to the script directory.
# Defaults: -RepoRoot = repo root derived from this script's location (four levels up);
#           -RunRoot  = <RepoRoot>/草稿/M5.5/复跑.
# Other machines: pass -MySqlBin (MySQL bin dir) and -Mvn17 (JDK 17 Maven wrapper/command, e.g. mvn17.cmd or
#                 mvn.cmd with JAVA_HOME=JDK 17); Maven local repo comes from that Maven's settings.xml.
[CmdletBinding()]
param(
    [string]$RepoRoot = '',
    [string]$RunRoot = '',
    [string]$MySqlBin = '',
    [string]$Mvn17 = '',
    [string]$M41Batch = 'm55',
    [ValidateSet(1,20)][int]$M41Rounds = 1,
    [ValidateSet(0,1,5)][int]$M59ClosureRounds = 1,
    [string]$TestClass = ''
)
$ErrorActionPreference = 'Continue'
$here = $PSScriptRoot
. (Join-Path $here '../../Local-Environment.ps1')
if (!$MySqlBin) { $MySqlBin = Split-Path -Parent (Get-TicketBookingMysqlClient) }
if (!$Mvn17) { $Mvn17 = Get-TicketBookingMaven }
$Mvn17 = (Get-Command $Mvn17 -ErrorAction Stop).Source
$java = Get-TicketBookingJava
Assert-TicketBookingJava17 $java
$env:JAVA_HOME = Split-Path -Parent (Split-Path -Parent $java)
if (-not $RepoRoot) {
    $derived = Join-Path $here '..\..\..\..'
    if (Test-Path (Join-Path $derived 'server\pom.xml')) { $RepoRoot = (Resolve-Path $derived).Path }
}
if (-not $RepoRoot) { throw 'Cannot derive the repository root. Pass -RepoRoot.' }
if (-not $RunRoot) { $RunRoot = Join-Path (Resolve-Path -LiteralPath $RepoRoot).Path '草稿\M5.5\复跑' }
$RunRoot = [IO.Path]::GetFullPath($RunRoot)
if ($RunRoot -eq [IO.Path]::GetFullPath($here)) { throw 'RunRoot must not be the script directory' }
$repo = (Resolve-Path -LiteralPath $RepoRoot).Path
$pom = Join-Path $repo 'server\pom.xml'
if (-not (Test-Path -LiteralPath $pom)) { throw "pom not found: $pom" }
if (-not (Test-Path (Join-Path $MySqlBin 'mysqld.exe'))) { throw "mysqld.exe not found under -MySqlBin: $MySqlBin" }

function Get-RegressionListener {
    # netstat also works where Windows CIM access is restricted.
    foreach ($line in (& netstat.exe -ano -p tcp)) {
        if ($line -match '^\s*TCP\s+(\S+):3306\s+\S+\s+LISTENING\s+(\d+)\s*$') {
            [pscustomobject]@{ LocalAddress = $Matches[1]; OwningProcess = [int]$Matches[2] }
        }
    }
}

$busy = @(Get-RegressionListener)
if ($busy.Count) { throw "127.0.0.1:3306 is already in use; keep existing services and do not take over" }

$run = Join-Path $RunRoot ('regression-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
$data = Join-Path $run 'data'
$logs = Join-Path $run 'logs'
New-Item -ItemType Directory -Force -Path $data, $logs | Out-Null
"RUN_DIR=$run"

Push-Location $data
& "$MySqlBin\mysqld.exe" --no-defaults --initialize-insecure --datadir=. --console *> (Join-Path $logs 'mysql-init.log')
$initExit = $LASTEXITCODE
Pop-Location
if ($initExit) { throw 'mysqld --initialize-insecure failed' }

$db = Start-Process "$MySqlBin\mysqld.exe" -WorkingDirectory $data -WindowStyle Hidden -PassThru `
    -ArgumentList '--no-defaults --standalone --console --datadir=. --pid-file=run.pid --port=3306 --bind-address=127.0.0.1 --mysqlx=OFF --skip-log-bin' `
    -RedirectStandardError (Join-Path $logs 'mysqld.err') -RedirectStandardOutput (Join-Path $logs 'mysqld.out')
$exitCode = 1
$owner = $null
try {
    $pidFile = Join-Path $data 'run.pid'
    for ($i = 0; $i -lt 80 -and -not (Test-Path $pidFile) -and -not $db.HasExited; $i++) { Start-Sleep -Milliseconds 500 }
    if ($db.HasExited) { throw 'mysqld exited during startup' }
    $owner = [int](Get-Content $pidFile)
    $own = @()
    for ($i = 0; $i -lt 40 -and $own.Count -ne 1 -and !$db.HasExited; $i++) {
        $own = @(Get-RegressionListener | Where-Object { $_.OwningProcess -eq $owner -and $_.LocalAddress -eq '127.0.0.1' })
        if ($own.Count -ne 1) { Start-Sleep -Milliseconds 250 }
    }
    if ($own.Count -ne 1) { throw "mysqld port ownership check failed (pid $owner)" }

    $pw = [guid]::NewGuid().ToString('N')
    $m41 = 'ticketm41' + ([guid]::NewGuid().ToString('N').Substring(0, 12))
    $bootstrap = @"
CREATE USER 'm55it'@'127.0.0.1' IDENTIFIED BY '$pw';
CREATE DATABASE ticket_booking_test CHARACTER SET utf8mb4;
CREATE DATABASE ticket_booking_m31 CHARACTER SET utf8mb4;
CREATE DATABASE $m41 CHARACTER SET utf8mb4;
GRANT ALL PRIVILEGES ON ticket_booking_test.* TO 'm55it'@'127.0.0.1';
GRANT ALL PRIVILEGES ON ticket_booking_m31.* TO 'm55it'@'127.0.0.1';
GRANT ALL PRIVILEGES ON $m41.* TO 'm55it'@'127.0.0.1';
FLUSH PRIVILEGES;
"@
    $mysqlArgs = @('--no-defaults', '--protocol=TCP', '-h', '127.0.0.1', '-P', '3306', '-u', 'root')
    $bootstrap | & "$MySqlBin\mysql.exe" @mysqlArgs --default-character-set=utf8mb4 -N -B 2> (Join-Path $logs 'bootstrap.err')
    if ($LASTEXITCODE) { throw 'database bootstrap failed' }
    if ($M59ClosureRounds) {
        "GRANT SELECT ON performance_schema.data_lock_waits TO 'm55it'@'127.0.0.1'; GRANT SELECT ON performance_schema.data_locks TO 'm55it'@'127.0.0.1';" | & "$MySqlBin\mysql.exe" @mysqlArgs -N -B
        if ($LASTEXITCODE) { throw 'competition lock observation grant failed' }
    }
    "created ticket_booking_test, ticket_booking_m31, $m41 (account m55it, random password kept out of logs)"

    $env:TICKET_BOOKING_VERIFY_DB = 'true'
    $env:TICKET_DB_URL = "jdbc:mysql://127.0.0.1:3306/$m41"
    $env:TICKET_DB_USER = 'm55it'
    $env:TICKET_DB_PASSWORD = $pw
    $env:TICKET_M41_ROUNDS = "$M41Rounds"
    $env:TICKET_M41_BATCH = $M41Batch
    $env:TICKET_M59_CLOSURE_ROUNDS = "$M59ClosureRounds"
    $env:TICKET_M55_DB_PORT = '3306'

    $log = Join-Path $logs 'full-regression.log'
    $enc = New-Object System.Text.UTF8Encoding($false)
    [IO.File]::WriteAllText($log, '', $enc)
    Push-Location $repo
    $mvnArgs = @('-B', '-ntp', '-f', $pom)
    $mavenRepo = Get-TicketBookingSetting 'TICKET_MAVEN_REPO'
    if (!$mavenRepo -and (Test-Path -LiteralPath 'C:/AboutPATH/maven-repo' -PathType Container)) { $mavenRepo = 'C:/AboutPATH/maven-repo' }
    if ($mavenRepo) { $mvnArgs += "-Dmaven.repo.local=$mavenRepo" }
    if ($TestClass) { $mvnArgs += @("-Dtest=$TestClass", 'test') } else { $mvnArgs += 'verify' }
    "MAVEN_GOAL=$($mvnArgs[-1])"
    & $Mvn17 @mvnArgs *>&1 | ForEach-Object {
        $line = "$_"; $line
        [IO.File]::AppendAllText($log, $line + "`r`n", $enc)
    }
    $exitCode = $LASTEXITCODE
    Pop-Location

    $text = Get-Content -LiteralPath $log -Raw -Encoding UTF8
    $perClass = [regex]::Matches($text, 'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+), Time elapsed: [^\r\n]* -- in ([\w.$]+)') |
        ForEach-Object { [ordered]@{ tests = [int]$_.Groups[1].Value; failures = [int]$_.Groups[2].Value; errors = [int]$_.Groups[3].Value; skipped = [int]$_.Groups[4].Value; cls = $_.Groups[5].Value } }
    $last = [regex]::Matches($text, 'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)\s*$', 'Multiline') | Select-Object -Last 1
    $summary = [ordered]@{
        at = (Get-Date).ToString('s'); mode = if ($TestClass) { 'targeted' } else { 'verify' }; testClass = $TestClass
        mvnExit = $exitCode; buildSuccess = ($text -match 'BUILD SUCCESS'); m41Database = $m41
        classes = $perClass
        total = if ($last) { [ordered]@{ tests = [int]$last.Groups[1].Value; failures = [int]$last.Groups[2].Value; errors = [int]$last.Groups[3].Value; skipped = [int]$last.Groups[4].Value } } else { $null }
    }
    $summaryJson = $summary | ConvertTo-Json -Depth 6
    $summaryJson
    [IO.File]::WriteAllText((Join-Path $run 'summary.json'), $summaryJson, (New-Object System.Text.UTF8Encoding($false)))
} catch {
    "REGRESSION_HARNESS_ERROR: $_"
    $_ | Out-String | Set-Content -LiteralPath (Join-Path $logs 'harness-error.txt') -Encoding UTF8
    $exitCode = 1
} finally {
    if ($owner -and @(Get-RegressionListener | Where-Object { $_.OwningProcess -eq $owner -and $_.LocalAddress -eq '127.0.0.1' }).Count -eq 1) {
        & "$MySqlBin\mysqladmin.exe" --no-defaults --protocol=TCP -h 127.0.0.1 -P 3306 -uroot shutdown 2>$null | Out-Null
    }
    if ($db -and -not $db.HasExited) { try { Wait-Process -Id $db.Id -Timeout 30 -ErrorAction Stop } catch { Stop-Process -Id $db.Id -Force -ErrorAction SilentlyContinue } }
}
"REGRESSION_EXIT=$exitCode"
exit $exitCode
