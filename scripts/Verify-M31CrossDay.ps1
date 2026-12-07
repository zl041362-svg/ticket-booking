#requires -Version 5.1
[CmdletBinding()]
param(
    [ValidateRange(1, 65535)]
    [int]$Port = 18080,
    [switch]$FullSuite
)

# Pure ASCII by design: Windows PowerShell 5.1 without a BOM misparses non-ASCII
# bytes. Chinese folder names are therefore assembled from code points.
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

$draftName = (@([char]0x8349, [char]0x7A3F) -join '')

$projectRoot = Split-Path -Parent $PSScriptRoot
$stamp = (Get-Date -Format 'yyyyMMdd-HHmmss-fff') + '-' + $PID
$runDir = Join-Path (Join-Path (Join-Path $projectRoot $draftName) 'M3.2') $stamp
$buildDir = Join-Path (Join-Path $projectRoot $draftName) 'server-build'
$reportDir = Join-Path $buildDir 'surefire-reports'
[void][IO.Directory]::CreateDirectory($runDir)

$logPath = Join-Path $runDir 'm31-crossday.log'
$ledgerPath = Join-Path $runDir 'm31-ledger.json'
$lockPath = Join-Path $env:TEMP 'ticket-booking-m31-maven.lock'
$utf8 = New-Object System.Text.UTF8Encoding($false)

$previousEncoding = [Console]::OutputEncoding
try { [Console]::OutputEncoding = $utf8 } catch { }

function Write-Log([string]$Message) {
    $line = '[' + (Get-Date -Format 'HH:mm:ss') + '] ' + $Message
    Write-Host $line
    [IO.File]::AppendAllText($logPath, $line + [Environment]::NewLine, $utf8)
}

function Test-TcpPort([string]$HostName, [int]$TcpPort) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $async = $client.BeginConnect($HostName, $TcpPort, $null, $null)
        if (!$async.AsyncWaitHandle.WaitOne(3000)) { return $false }
        $client.EndConnect($async)
        return $true
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

function Enter-MavenLock {
    $deadline = (Get-Date).AddMinutes(25)
    while ($true) {
        try {
            return [IO.File]::Open($lockPath, [IO.FileMode]::CreateNew, [IO.FileAccess]::ReadWrite,
                [IO.FileShare]::None)
        } catch [IO.IOException] {
            if ((Get-Date) -gt $deadline) {
                throw ("Timed out after 25 minutes waiting for the Maven lock: " + $lockPath +
                    ". Another Maven build is holding it; if no build is running, delete that file and retry.")
            }
            Start-Sleep -Seconds 2
        }
    }
}

function Get-SurefireResult([string]$ClassName) {
    $path = Join-Path $reportDir ("TEST-cn.edu.sunshine.ticketbooking.order." + $ClassName + ".xml")
    if (!(Test-Path -LiteralPath $path)) {
        throw ("Missing surefire report: " + $path)
    }
    $reportText = [IO.File]::ReadAllText($path, $utf8)
    [xml]$xml = $reportText
    $suite = $xml.DocumentElement
    $tests = [int]$suite.GetAttribute('tests')
    $failures = [int]$suite.GetAttribute('failures')
    $errors = [int]$suite.GetAttribute('errors')
    $skipped = [int]$suite.GetAttribute('skipped')
    if ($tests -le 0 -or $failures -ne 0 -or $errors -ne 0 -or $skipped -ne 0) {
        throw ("Surefire report is empty, skipped or failed: " + $path +
            " tests=$tests failures=$failures errors=$errors skipped=$skipped")
    }
    # Surefire properties can contain process configuration. Archive only the result counts.
    [IO.File]::WriteAllLines((Join-Path $runDir ($ClassName + '.txt')),
        @("tests=$tests failures=$failures errors=$errors skipped=$skipped"), $utf8)
    return $tests
}

$exitCode = 1
try {
    Write-Log '===== M31 cross-day verification ====='
    Write-Log ("Project root: " + $projectRoot)

    if (!(Test-TcpPort '127.0.0.1' 3306)) {
        throw 'MySQL is not listening on 127.0.0.1:3306. Start the local MySQL 8.4 instance first.'
    }
    Write-Log 'MySQL 3306 is listening.'

    # Local-Environment.ps1 is UTF-8 without BOM; Windows PowerShell 5.1 would
    # misread it as ANSI if dot-sourced, so decode explicitly and evaluate.
    $environmentCode = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'Local-Environment.ps1'), $utf8)
    Invoke-Expression $environmentCode
    $settings = Get-TicketBookingDatabaseSettings -Profile test -Port $Port
    $settings['TICKET_BOOKING_VERIFY_DB'] = 'true'
    $testUser = $settings['TICKET_DB_USER'].Replace("'", "''")

    $bootstrapSql = @"
CREATE DATABASE IF NOT EXISTS ticket_booking_m31 CHARACTER SET utf8mb4;
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, REFERENCES, INDEX, ALTER
    ON ticket_booking_m31.* TO '$testUser'@'127.0.0.1';
FLUSH PRIVILEGES;
"@
    $mysql84 = Join-Path $env:LOCALAPPDATA 'TicketBooking/mysql84/mysql84.ps1'
    if (!(Test-Path -LiteralPath $mysql84)) {
        throw ("MySQL helper not found: " + $mysql84)
    }
    $bootstrapOutput = $bootstrapSql | & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $mysql84 -Action shell -Profile root 2>&1
    [IO.File]::AppendAllText($logPath, (($bootstrapOutput | ForEach-Object { "$_" }) -join [Environment]::NewLine) + [Environment]::NewLine, $utf8)
    if ($LASTEXITCODE -ne 0) {
        throw ("Could not create/grant ticket_booking_m31. Minimal manual fix: run " + $mysql84 +
            " -Action shell -Profile root and paste:" + [Environment]::NewLine + $bootstrapSql +
            "Output: " + (($bootstrapOutput | ForEach-Object { "$_" }) -join ' '))
    }
    Write-Log 'Database ticket_booking_m31 is present and granted to the test user.'

    $maven = (Get-Command 'mvn17.cmd' -ErrorAction Stop).Source
    Write-Log ("Waiting for Maven lock: " + $lockPath)
    $lock = Enter-MavenLock
    Write-Log 'Maven lock acquired.'
    try {
        $mavenArgs = @(
            '-B', '-ntp',
            '-Dmaven.repo.local=C:/AboutPATH/maven-repo',
            '-f', (Join-Path $projectRoot 'server/pom.xml')
        )
        if (!$FullSuite) { $mavenArgs += '-Dtest=M31CrossDayAcceptanceTest,M31ControlledRollbackTest' }
        $mavenArgs += 'test'
        $mavenOutput = @()
        $mavenExit = 1
        Invoke-TicketBookingWithEnvironment -Settings $settings -Action {
            Push-Location $projectRoot
            $priorPreference = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            try {
                # Native stderr (JDK warnings, test failures) must not become a
                # terminating NativeCommandError under the script-level Stop policy.
                $script:mavenOutput = @(& $maven @mavenArgs *>&1 | ForEach-Object { "$_" })
                $script:mavenExit = $LASTEXITCODE
            } finally {
                $ErrorActionPreference = $priorPreference
                Pop-Location
            }
        }
        $mavenOutput = @($script:mavenOutput)
        $mavenExit = $script:mavenExit
        [IO.File]::AppendAllText($logPath, (($mavenOutput | ForEach-Object { "$_" }) -join [Environment]::NewLine) + [Environment]::NewLine, $utf8)
        $mavenOutput | Select-Object -Last 40 | ForEach-Object { Write-Host "$_" }
        if ($mavenExit -ne 0) {
            throw ("Maven test run failed with exit code " + $mavenExit + ". See " + $logPath)
        }
        Write-Log 'Maven returned 0.'
        $crossDayTests = Get-SurefireResult 'M31CrossDayAcceptanceTest'
        $rollbackTests = Get-SurefireResult 'M31ControlledRollbackTest'
        Write-Log ("Surefire: M31CrossDayAcceptanceTest tests=" + $crossDayTests +
            ", M31ControlledRollbackTest tests=" + $rollbackTests)
        if ($FullSuite) { $null = Get-SurefireResult 'M32ClosingIntegrationTest' }

        # The next run replaces the fixture, so export it while still holding the lock.
        $readLedger = Join-Path $PSScriptRoot 'Read-M31Ledger.ps1'
        & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $readLedger -Output $ledgerPath
        if ($LASTEXITCODE -ne 0) {
            throw ("Ledger generation failed with exit code " + $LASTEXITCODE + ". See " + $readLedger)
        }
    } finally {
        $lock.Close()
        if (Test-Path -LiteralPath $lockPath) { Remove-Item -LiteralPath $lockPath -Force }
        Write-Log 'Maven lock released.'
    }

    $exitCode = 0
    Write-Host ''
    Write-Host 'PASS: M31 cross-day acceptance and controlled rollback.'
    Write-Host ("Log         : " + $logPath)
    Write-Host ("Ledger JSON : " + $ledgerPath)
    Write-Log 'PASS'
} catch {
    $message = $_.Exception.Message
    Write-Host ''
    Write-Host ('FAIL: ' + $message)
    try { [IO.File]::AppendAllText($logPath, ('FAIL: ' + $message + [Environment]::NewLine), $utf8) } catch { }
    $exitCode = 1
} finally {
    try { [Console]::OutputEncoding = $previousEncoding } catch { }
}

exit $exitCode
