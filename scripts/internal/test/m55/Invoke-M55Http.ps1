# M5.5 backend real-HTTP verification harness (PS 5.1 compatible, ASCII only).
# Place at <repo>/scripts/internal/test/m55 together with Verify-M55Http.mjs.
# Starts a throw-away MySQL 8.4 instance and one backend JAR on free loopback ports, runs Verify-M55Http.mjs,
# then stops both. MySQL data, logs and evidence go to <RunRoot>/http-<timestamp>, never to the script directory.
# Defaults: -RepoRoot = repo root derived from this script's location (four levels up);
#           -RunRoot  = <RepoRoot>/草稿/M5.5/复跑.
# Other machines: pass -MySqlBin (MySQL bin dir), -JavaHome (JDK 17), -VerifyScript to override defaults;
#                 node.exe must be on PATH; -RepoRoot/-RunRoot are explicit when scripts live elsewhere.
# Optional -SnapshotDataPath points to a stopped, isolated data directory containing the selected database. It is copied,
# together with its sibling media directory, to the new run before MySQL starts.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$JarPath,
    [string]$RepoRoot = '',
    [string]$RunRoot = '',
    [string]$MySqlBin = '',
    [string]$JavaHome = '',
    [string]$VerifyScript = '',
    [string]$SnapshotDataPath = '',
    [ValidateSet('m55verify','ticket_booking_m31')][string]$DatabaseName = 'm55verify',
    [int]$MySqlPort = 0,
    [int]$HttpPort = 0,
    [switch]$BaselineOk
)
$ErrorActionPreference = 'Continue'
$here = $PSScriptRoot
. (Join-Path $here '../../Local-Environment.ps1')
if (!$MySqlBin) { $MySqlBin = Split-Path -Parent (Get-TicketBookingMysqlClient) }
if (!$JavaHome) { $JavaHome = Split-Path -Parent (Split-Path -Parent (Get-TicketBookingJava)) }
$jar = (Resolve-Path -LiteralPath $JarPath).Path
$java = (Resolve-Path (Join-Path $JavaHome 'bin\java.exe')).Path
$node = (Get-Command node).Source
if (-not $VerifyScript) { $VerifyScript = Join-Path $here 'Verify-M55Http.mjs' }
$verify = (Resolve-Path -LiteralPath $VerifyScript).Path
if ($SnapshotDataPath) { $SnapshotDataPath = (Resolve-Path -LiteralPath $SnapshotDataPath).Path }
if (-not $MySqlBin -or -not (Test-Path (Join-Path $MySqlBin 'mysqld.exe'))) { throw "mysqld.exe not found under -MySqlBin: $MySqlBin" }
if (-not $PSBoundParameters.ContainsKey('RepoRoot') -and -not $RunRoot) {
    $derived = Join-Path $here '..\..\..\..'
    if (Test-Path (Join-Path $derived 'server\pom.xml')) { $RepoRoot = (Resolve-Path $derived).Path }
}
if (-not $RunRoot) {
    if (-not $RepoRoot) { throw 'Cannot derive the repository root. Pass -RepoRoot or -RunRoot.' }
    $RunRoot = Join-Path (Resolve-Path -LiteralPath $RepoRoot).Path '草稿\M5.5\复跑'
}
$RunRoot = [IO.Path]::GetFullPath($RunRoot)
if ($RunRoot -eq [IO.Path]::GetFullPath($here)) { throw 'RunRoot must not be the script directory' }

function Get-HttpListener([int]$port) {
    foreach ($line in (& netstat.exe -ano -p tcp)) {
        if ($line -match "^\s*TCP\s+(\S+):$port\s+\S+\s+LISTENING\s+(\d+)\s*$") {
            [pscustomobject]@{ LocalAddress = $Matches[1]; OwningProcess = [int]$Matches[2] }
        }
    }
}
function Get-FreePort([int]$start, [int]$end) {
    for ($p = $start; $p -le $end; $p++) {
        $l = @(Get-HttpListener $p)
        if ($l.Count -eq 0) { return $p }
    }
    throw "no free port in $start-$end"
}
if ($MySqlPort -eq 0) { $MySqlPort = Get-FreePort 33611 33630 } else {
    if (@(Get-HttpListener $MySqlPort).Count) { throw "port $MySqlPort is busy" }
}
if ($HttpPort -eq 0) { $HttpPort = Get-FreePort 18111 18130 } else {
    if (@(Get-HttpListener $HttpPort).Count) { throw "port $HttpPort is busy" }
}

$run = Join-Path $RunRoot ('http-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
$data = Join-Path $run 'data'
$logs = Join-Path $run 'logs'
$media = Join-Path $run 'media'
New-Item -ItemType Directory -Force -Path $data, $logs, $media | Out-Null
"RUN_DIR=$run"
"mysql port=$MySqlPort http port=$HttpPort jar=$jar"

Push-Location $data
if ($SnapshotDataPath) {
    $source = (Resolve-Path -LiteralPath $SnapshotDataPath).Path
    if (!(Test-Path -LiteralPath (Join-Path $source $DatabaseName) -PathType Container) -or
        (Test-Path -LiteralPath (Join-Path $source 'run.pid'))) { throw 'Snapshot must be an offline isolated database with the selected schema' }
    Get-ChildItem -LiteralPath $source -Force | ForEach-Object {
        Copy-Item -LiteralPath $_.FullName -Destination $data -Recurse -Force -ErrorAction Stop
    }
    $sourceMedia = Join-Path (Split-Path -Parent $source) 'media'
    if (Test-Path -LiteralPath $sourceMedia -PathType Container) {
        Get-ChildItem -LiteralPath $sourceMedia -Force | ForEach-Object {
            Copy-Item -LiteralPath $_.FullName -Destination $media -Recurse -Force -ErrorAction Stop
        }
    }
    $initExit = 0
    "copied offline $DatabaseName snapshot" | Set-Content -LiteralPath (Join-Path $logs 'mysql-init.log')
} else {
    & "$MySqlBin\mysqld.exe" --no-defaults --initialize-insecure --datadir=. --console *> (Join-Path $logs 'mysql-init.log')
    $initExit = $LASTEXITCODE
}
Pop-Location
if ($initExit) { throw 'mysqld --initialize-insecure failed' }

$db = Start-Process "$MySqlBin\mysqld.exe" -WorkingDirectory $data -WindowStyle Hidden -PassThru `
    -ArgumentList "--no-defaults --standalone --console --datadir=. --pid-file=run.pid --port=$MySqlPort --bind-address=127.0.0.1 --mysqlx=OFF --skip-log-bin" `
    -RedirectStandardError (Join-Path $logs 'mysqld.err') -RedirectStandardOutput (Join-Path $logs 'mysqld.out')
$app = $null
$exitCode = 1
$owner = $null
try {
    $pidFile = Join-Path $data 'run.pid'
    for ($i = 0; $i -lt 80 -and -not (Test-Path $pidFile) -and -not $db.HasExited; $i++) { Start-Sleep -Milliseconds 500 }
    if ($db.HasExited) { throw 'mysqld exited during startup' }
    $owner = [int](Get-Content $pidFile)
    $own = @()
    for ($i = 0; $i -lt 40 -and $own.Count -ne 1 -and !$db.HasExited; $i++) {
        $own = @(Get-HttpListener $MySqlPort | Where-Object { $_.OwningProcess -eq $owner -and $_.LocalAddress -eq '127.0.0.1' })
        if ($own.Count -ne 1) { Start-Sleep -Milliseconds 250 }
    }
    if ($own.Count -ne 1) { throw "mysqld port ownership check failed (pid $owner)" }

    $pw = [guid]::NewGuid().ToString('N')
    $snapshotSuffix = [guid]::NewGuid().ToString('N').Substring(0,8)
    $dbUser = if ($SnapshotDataPath) { 'm55snap' + $snapshotSuffix } else { 'm55it' }
    $adminUser = if ($SnapshotDataPath) { 'm55admin' + $snapshotSuffix } else { 'm55admin' }
    $createDatabase = if ($SnapshotDataPath) { '' } else { "CREATE DATABASE $DatabaseName CHARACTER SET utf8mb4;" }
    $bootstrap = "CREATE USER '$dbUser'@'127.0.0.1' IDENTIFIED BY '$pw'; $createDatabase GRANT ALL ON ${DatabaseName}.* TO '$dbUser'@'127.0.0.1'; FLUSH PRIVILEGES;"
    $mysqlArgs = @('--no-defaults', '--protocol=TCP', '-h', '127.0.0.1', '-P', "$MySqlPort", '-u', 'root')
    $bootstrap | & "$MySqlBin\mysql.exe" @mysqlArgs --default-character-set=utf8mb4 -N -B 2> (Join-Path $logs 'bootstrap.err')
    if ($LASTEXITCODE) { throw 'database bootstrap failed' }

    $env:TICKET_DB_URL = "jdbc:mysql://127.0.0.1:$MySqlPort/$DatabaseName"
    $env:TICKET_DB_USER = $dbUser
    $env:TICKET_DB_PASSWORD = $pw
    $env:SPRING_PROFILES_ACTIVE = 'local'
    $env:SERVER_ADDRESS = '127.0.0.1'
    $env:SERVER_PORT = "$HttpPort"
    $env:TICKET_MEDIA_ROOT = $media
    $env:TICKET_ADMIN_USERNAME = $adminUser
    $adminPw = 'Aa1!' + [guid]::NewGuid().ToString('N')
    $env:TICKET_ADMIN_PASSWORD = $adminPw
    $app = Start-Process $java -WorkingDirectory $run -WindowStyle Hidden -PassThru `
        -ArgumentList "-Duser.timezone=Asia/Shanghai -jar `"$jar`"" `
        -RedirectStandardOutput (Join-Path $logs 'app.out') -RedirectStandardError (Join-Path $logs 'app.err')

    $up = $false
    for ($i = 0; $i -lt 180 -and -not $app.HasExited; $i++) {
        try {
            $h = Invoke-RestMethod "http://127.0.0.1:$HttpPort/actuator/health" -TimeoutSec 2
            if ($h.status -eq 'UP') { $up = $true; break }
        } catch { Start-Sleep -Milliseconds 500 }
    }
    if (-not $up) { throw 'backend health check failed' }
    $appOwn = @(Get-HttpListener $HttpPort | Where-Object { $_.OwningProcess -eq $app.Id -and $_.LocalAddress -eq '127.0.0.1' })
    if ($appOwn.Count -ne 1) { throw 'backend port ownership check failed' }
    # Health can become UP before the ApplicationRunner finishes seeding the administrator.
    $adminReady = $false
    for ($i = 0; $i -lt 40 -and !$app.HasExited; $i++) {
        $count = & "$MySqlBin\mysql.exe" @mysqlArgs -N -B $DatabaseName -e "SELECT COUNT(*) FROM accounts WHERE username='$adminUser' AND role='ADMIN'" 2>$null
        if ($LASTEXITCODE -eq 0 -and $count -eq '1') { $adminReady = $true; break }
        Start-Sleep -Milliseconds 250
    }
    if (!$adminReady) { throw 'isolated administrator bootstrap did not complete' }

    $evidence = Join-Path $run 'evidence.json'
    $nodeArgs = @($verify, "--base-url=http://127.0.0.1:$HttpPort", "--mysql=$MySqlBin\mysql.exe",
        "--mysql-port=$MySqlPort", "--db=$DatabaseName", "--user=$dbUser", "--password=$pw",
        "--admin-user=$adminUser", "--admin-password=$adminPw", "--evidence=$evidence")
    if ($BaselineOk) { $nodeArgs += '--baseline-ok' }
    & $node $nodeArgs 2>&1 | ForEach-Object { "$_" } | Tee-Object -FilePath (Join-Path $logs 'verify.out')
    $exitCode = $LASTEXITCODE
} catch {
    "HARNESS_ERROR: $_"
    $_ | Out-String | Set-Content -LiteralPath (Join-Path $logs 'harness-error.txt') -Encoding UTF8
    $exitCode = 1
} finally {
    if ($app -and -not $app.HasExited) { Stop-Process -Id $app.Id -ErrorAction SilentlyContinue }
    if ($owner -and @(Get-HttpListener $MySqlPort | Where-Object { $_.OwningProcess -eq $owner -and $_.LocalAddress -eq '127.0.0.1' }).Count -eq 1) {
        & "$MySqlBin\mysqladmin.exe" --no-defaults --protocol=TCP -h 127.0.0.1 -P $MySqlPort -uroot shutdown 2>$null | Out-Null
    }
    if ($db -and -not $db.HasExited) { try { Wait-Process -Id $db.Id -Timeout 30 -ErrorAction Stop } catch { Stop-Process -Id $db.Id -Force -ErrorAction SilentlyContinue } }
    if ($app -and -not $app.HasExited) { try { Wait-Process -Id $app.Id -Timeout 20 -ErrorAction Stop } catch { Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue } }
    "EXIT_CODE=$exitCode"
}
exit $exitCode
