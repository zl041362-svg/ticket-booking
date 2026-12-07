#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateSet('Trial', 'Formal')]
    [string]$Mode = 'Formal'
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Local-Environment.ps1')
$repo = Split-Path -Parent $PSScriptRoot
$mysqlHome = Join-Path $env:LOCALAPPDATA 'TicketBooking/mysql84'
$mysqlRunner = Join-Path $mysqlHome 'mysql84.ps1'
$mysql = (Get-Command mysql.exe -ErrorAction Stop).Source
$root = Import-Clixml -LiteralPath (Join-Path $mysqlHome 'credentials-root.xml')
$maven = (Get-Command mvn17.cmd -ErrorAction Stop).Source
$batch = [guid]::NewGuid().ToString('N').Substring(0, 12)
$schema = "ticketm41$batch"
$account = "m41_$batch"
$password = [guid]::NewGuid().ToString('N')
$roundCount = @{Trial = 1; Formal = 20}[$Mode]
$logs = Join-Path $repo "草稿/M4.1/$Mode-$batch"
[void][IO.Directory]::CreateDirectory($logs)
$log = Join-Path $logs 'maven.log'

function Invoke-AdminSql([string]$Sql) {
    Invoke-TicketBookingWithEnvironment -Settings @{MYSQL_PWD = $root.GetNetworkCredential().Password} -Action {
        $result = $Sql | & $mysql --protocol=TCP -h 127.0.0.1 -P 3306 -u $root.UserName --batch --skip-column-names
        if ($LASTEXITCODE) { throw 'MySQL 验收管理语句执行失败。' }
        $result
    }
}

$startedMysql = $false
$createdSchema = $false
$createdUser = $false
Write-Host "M4.1 $Mode 记录目录 $logs"

try {
    if (!(Get-NetTCPConnection -State Listen -LocalPort 3306 -ErrorAction SilentlyContinue)) {
        & $mysqlRunner -Action start -Profile root | Out-Null
        $startedMysql = $true
    }
    $mysqlVersion = Invoke-AdminSql 'SELECT VERSION();'
    if ($mysqlVersion -notmatch '^8\.4\.') { throw "验收要求 MySQL 8.4，实际 $mysqlVersion。" }
    Invoke-AdminSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;" | Out-Null
    $createdSchema = $true
    Invoke-AdminSql "CREATE USER '$account'@'127.0.0.1' IDENTIFIED BY '$password';" | Out-Null
    $createdUser = $true
    Invoke-AdminSql "GRANT ALL PRIVILEGES ON $schema.* TO '$account'@'127.0.0.1';" | Out-Null
    $initialTables = [int](Invoke-AdminSql "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$schema';")
    if ($initialTables -ne 0) { throw '竞争试验库必须从空库开始。' }

    Invoke-TicketBookingWithEnvironment -Settings @{
        TICKET_DB_URL = "jdbc:mysql://127.0.0.1:3306/$schema"
        TICKET_DB_USER = $account
        TICKET_DB_PASSWORD = $password
        TICKET_M41_ROUNDS = "$roundCount"
        TICKET_M41_BATCH = $batch
    } -Action {
        $selection = 'M41CompetitionIntegrationTest'
        if ($Mode -eq 'Trial') { $selection += '#lastSeat+paymentAndExpiry+refundAndRedemption' }
        & $maven -B -ntp '-Dmaven.repo.local=C:/AboutPATH/maven-repo' -f (Join-Path $repo 'server/pom.xml') "-Dtest=$selection" '-DargLine=-Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8' test *> $log
        if ($LASTEXITCODE) { throw "测试失败，保留本批原始日志 $log。" }
    }

    $content = Get-Content -LiteralPath $log
    $rounds = @($content | Where-Object { $_ -clike 'M41 ROUND *' } | ForEach-Object { $_.Substring(10) })
    $verified = @($content | Where-Object { $_ -clike 'M41 PASS *' })
    $cross = @($content | Where-Object { $_ -clike 'M41 CROSS *' } | ForEach-Object { $_.Substring(10) })
    $parsed = @($rounds | ConvertFrom-Json -DateKind String)
    foreach ($scenario in @('LAST_SEAT', 'PAYMENT_EXPIRY', 'REFUND_REDEMPTION')) {
        $subset = @($parsed | Where-Object scenario -CEQ $scenario)
        $ordinals = ($subset.round | Sort-Object) -join ','
        if ($ordinals -cne ((1..$roundCount) -join ',')) { throw "$scenario 轮次缺失或重复。" }
        foreach ($record in $subset) {
            if ("M41 PASS $scenario $($record.round)" -cnotin $verified) { throw "$scenario 有未通过断言的轮次。" }
        }
    }
    if ($parsed.Count -ne 3 * $roundCount -or $verified.Count -ne $parsed.Count) { throw '原始记录数异常。' }
    if ($Mode -eq 'Formal' -and $cross.Count -ne 1) { throw '跨景点收盘证据缺失。' }

    $rounds | Set-Content -LiteralPath (Join-Path $logs 'rounds.ndjson') -Encoding utf8
    if ($cross.Count) {
        $cross | Set-Content -LiteralPath (Join-Path $logs 'cross-attraction.json') -Encoding utf8
    }
    $actions = @($parsed.actions | ForEach-Object { $_ })
    $summary = [ordered]@{
        batch = $batch; mode = $Mode; executedHead = (git -C $repo rev-parse HEAD)
        businessBaseline = (git -C $repo rev-parse 'm3.2-baseline^{commit}')
        mysqlVersion = $mysqlVersion; initialTables = $initialTables; records = $parsed.Count
        roundCounts = @($parsed | Group-Object scenario | ForEach-Object { @{scenario = $_.Name; rounds = $_.Count} })
        businessRejections = @($actions | Where-Object status -eq 409 | Group-Object code | ForEach-Object { @{code = $_.Name; count = $_.Count} })
        systemFailures = @($actions | Where-Object { $null -ne $_.status -and $_.status -ge 500 }).Count
        preparationFailures = 0
        approvalAccepted202 = @($actions | Where-Object status -eq 202).Count
        crossAttractionCheck = $cross.Count -eq 1
        rawSha256 = (Get-FileHash (Join-Path $logs 'rounds.ndjson')).Hash
    }
} finally {
    try {
        if ($createdUser) { Invoke-AdminSql "DROP USER '$account'@'127.0.0.1';" | Out-Null }
        if ($createdSchema) { Invoke-AdminSql "DROP DATABASE $schema;" | Out-Null }
    } finally {
        if ($startedMysql) { & $mysqlRunner -Action stop | Out-Null }
    }
}
$summary.temporarySchemaRemoved = $true
$summary.mysqlStartedByVerifier = $startedMysql
$summary | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $logs 'summary.json') -Encoding utf8
$summary | ConvertTo-Json -Depth 6
