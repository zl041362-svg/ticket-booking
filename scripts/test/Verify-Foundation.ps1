#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateRange(1, 65535)]
    [int]$Port = 18080
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
. (Join-Path $PSScriptRoot '../Local-Environment.ps1')

$projectRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$drafts = Join-Path $projectRoot '草稿'
$buildDirectory = Join-Path $drafts 'server-build'
$jar = Join-Path $buildDirectory 'ticket-booking-server-0.1.0-SNAPSHOT.jar'
$quotaReport = Join-Path $buildDirectory 'surefire-reports/TEST-cn.edu.sunshine.ticketbooking.catalog.SessionQuotaIntegrationTest.xml'
$java = Get-TicketBookingJava
Assert-TicketBookingJava17 $java
$mysql = (Get-TicketBookingMysqlClient)
$baseUrl = "http://127.0.0.1:$Port"
$sessionUrl = "$baseUrl/api/v1/sessions/DEMO-AM-001"
$runStartedAt = Get-Date
$runId = $runStartedAt.ToString('yyyyMMdd-HHmmssfff')
$logDirectory = Join-Path $drafts ('运行日志/' + $runStartedAt.ToString('yyyy-MM-dd'))
$settings = Get-TicketBookingDatabaseSettings -Profile test -Port $Port
$settings['TICKET_BOOKING_VERIFY_DB'] = 'true'

function Assert-Condition([bool]$Condition, [string]$Message) {
    if (!$Condition) {
        throw $Message
    }
}

function Assert-QuotaIntegrationTestsRan([datetime]$BuildStartedUtc) {
    $report = Get-Item -LiteralPath $quotaReport -ErrorAction SilentlyContinue
    Assert-Condition ($report -and $report.LastWriteTimeUtc -ge $BuildStartedUtc) '本轮未生成票额集成测试报告。'
    $suite = ([xml](Get-Content -LiteralPath $report.FullName -Raw)).DocumentElement
    Assert-Condition ($suite.LocalName -eq 'testsuite' -and [int]$suite.GetAttribute('tests') -gt 0 -and
        $suite.GetAttribute('skipped') -eq '0' -and $suite.GetAttribute('failures') -eq '0' -and
        $suite.GetAttribute('errors') -eq '0') '本轮票额集成测试为空、跳过或存在失败。'
    Write-Output "通过：本轮实际执行 $($suite.GetAttribute('tests')) 项票额集成测试。"
}

function Invoke-TestQuery([string]$Sql, [int]$ExpectedError = 0) {
    Invoke-TicketBookingWithEnvironment -Settings @{ MYSQL_PWD = $env:TICKET_DB_PASSWORD } -Action {
        $result = & $mysql --protocol=TCP -h 127.0.0.1 -P 3306 -u $env:TICKET_DB_USER --database=ticket_booking_test --batch --skip-column-names "--execute=$Sql" 2>&1
        $code = $LASTEXITCODE
        if ($ExpectedError) {
            Assert-Condition ($code -ne 0 -and ($result -join ' ') -match "ERROR $ExpectedError\b") "预期 MySQL 错误 $ExpectedError，实际为 $result"
            return
        }
        Assert-Condition ($code -eq 0) "测试库查询失败。$result"
        $result
    }
}

function Test-ApiContract {
    $response = Invoke-WebRequest $sessionUrl -TimeoutSec 5
    $session = $response.Content | ConvertFrom-Json
    Assert-Condition (($response.Headers['Cache-Control'] -join ',') -eq 'no-store') '场次响应必须禁止缓存。'
    Assert-Condition ($response.StatusCode -eq 200 -and $session.code -eq 'DEMO-AM-001' -and
        $session.attractionCode -eq 'QINGLAN' -and $session.attractionName -eq '青岚山景区') '场次的编号或景点信息不正确。'
    Assert-Condition ($response.Content -match '"startsAt":"2030-01-01T10:00:00\+08:00"' -and
        $response.Content -match '"endsAt":"2030-01-01T11:00:00\+08:00"' -and
        $response.Content -match '"salesCutoffAt":"2030-01-01T09:55:00\+08:00"') '场次时间或北京时间偏移不正确。'
    $liveBalance = Invoke-TestQuery @'
SELECT CONCAT_WS(':', capacity, available_count, reserved_count, sold_count)
FROM visit_sessions WHERE code='DEMO-AM-001';
'@
    $quota = $session.quota
    $httpBalance = "$($quota.capacity):$($quota.available):$($quota.reserved):$($quota.sold)"
    Assert-Condition ($httpBalance -ceq $liveBalance -and $quota.capacity -eq
        $quota.available + $quota.reserved + $quota.sold) '示例场次接口票额与数据库不一致。'

    foreach ($case in @(
        @{ Code = 'MISSING'; Status = 404; Detail = '场次不存在' },
        @{ Code = 'bad-code'; Status = 400; Detail = '场次编号格式无效' }
    )) {
        $errorResponse = Invoke-WebRequest "$baseUrl/api/v1/sessions/$($case.Code)" -TimeoutSec 5 -SkipHttpErrorCheck
        $problem = [Text.Encoding]::UTF8.GetString($errorResponse.RawContentStream.ToArray()) | ConvertFrom-Json
        Assert-Condition ($errorResponse.StatusCode -eq $case.Status -and $problem.status -eq $case.Status -and
            $problem.detail -eq $case.Detail -and ($errorResponse.Headers['Content-Type'] -join ' ') -match 'application/problem\+json') (
            "场次 $($case.Code) 的错误响应改变。"
        )
        Assert-Condition (($errorResponse.Headers['Cache-Control'] -join ',') -eq 'no-store') '场次错误响应必须禁止缓存。'
    }
}

function Test-SessionConstraints {
    $fixtureCode = 'QA-FDN-' + [guid]::NewGuid().ToString('N').Substring(0, 12).ToUpperInvariant()
    $fixtureUrl = "$baseUrl/api/v1/sessions/$fixtureCode"
    [void](Invoke-TestQuery @"
START TRANSACTION;
INSERT INTO attractions(code, name) VALUES ('$fixtureCode', 'Foundation test fixture');
INSERT INTO visit_sessions(code, attraction_id, starts_at, ends_at, sales_cutoff_at, capacity)
VALUES ('$fixtureCode', LAST_INSERT_ID(), '2030-01-02 10:00:00', '2030-01-02 11:00:00', '2030-01-02 09:55:00', 6);
COMMIT;
"@)
    try {
        $initial = Invoke-RestMethod $fixtureUrl -TimeoutSec 5
        Assert-Condition ($initial.quota.capacity -eq 6 -and $initial.quota.available -eq 6 -and
            $initial.quota.reserved -eq 0 -and $initial.quota.sold -eq 0) '独立测试场次的初始票额不正确。'
        $updatedRows = Invoke-TestQuery @"
UPDATE visit_sessions SET capacity=7, reserved_count=2 WHERE code='$fixtureCode';
SELECT ROW_COUNT();
"@
        Assert-Condition ($updatedRows -eq '1') '独立测试场次票额未更新。'
        $changed = Invoke-RestMethod $fixtureUrl -TimeoutSec 5
        Assert-Condition ($changed.quota.capacity -eq 7 -and $changed.quota.available -eq 5 -and
            $changed.quota.reserved -eq 2) '接口未读到数据库中的票额变动。'
        foreach ($invalidAssignment in @('reserved_count=8', 'sold_count=-1', 'sales_cutoff_at=ends_at')) {
            Invoke-TestQuery "START TRANSACTION; UPDATE visit_sessions SET $invalidAssignment WHERE code='$fixtureCode'; ROLLBACK;" -ExpectedError 3819
        }
        Invoke-TestQuery -ExpectedError 1062 -Sql @"
START TRANSACTION;
INSERT INTO visit_sessions(code, attraction_id, starts_at, ends_at, sales_cutoff_at, capacity)
SELECT 'DUP-$fixtureCode', attraction_id, starts_at, ends_at, sales_cutoff_at, capacity
FROM visit_sessions WHERE code='$fixtureCode';
ROLLBACK;
"@
    } finally {
        [void](Invoke-TestQuery @"
START TRANSACTION;
DELETE FROM visit_sessions WHERE code='$fixtureCode';
DELETE FROM attractions WHERE code='$fixtureCode';
COMMIT;
"@)
    }
}

function Test-SeedQuotaHistory {
    $opening = Invoke-TestQuery @'
SELECT COUNT(*) FROM session_quota_events e
JOIN visit_sessions s ON e.opening_session_id = s.id
WHERE s.code = 'DEMO-AM-001' AND e.capacity = 6 AND e.reserved_count = 0 AND e.sold_count = 0;
'@
    Assert-Condition ($opening -eq '1') '示例场次缺少票额期初记录或期初票额不正确。'
    $matchesLatest = Invoke-TestQuery @'
SELECT COUNT(*) FROM visit_sessions s
JOIN session_quota_events e ON e.id = (
    SELECT id FROM session_quota_events WHERE session_id = s.id
    ORDER BY occurred_at_utc DESC, id DESC LIMIT 1
)
WHERE s.code = 'DEMO-AM-001' AND e.capacity = s.capacity
  AND e.reserved_count = s.reserved_count AND e.sold_count = s.sold_count;
'@
    Assert-Condition ($matchesLatest -eq '1') '示例场次的当前票额与最新历史记录不一致。'
}

function Invoke-WithTestBackend([string]$Stage, [scriptblock]$Check) {
    Assert-Condition (!(Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)) "端口 $Port 已被占用。"
    $log = Join-Path $logDirectory "$runId-$Stage.log"
    $errorLog = Join-Path $logDirectory "$runId-$Stage-error.log"
    $backend = Start-Process -FilePath $java -ArgumentList ('-jar "' + $jar + '"') -PassThru -WindowStyle Hidden -RedirectStandardOutput $log -RedirectStandardError $errorLog
    try {
        $deadline = (Get-Date).AddSeconds(25)
        do {
            Assert-Condition (!$backend.HasExited) "测试进程提前退出。日志位于 $log"
            $listener = Get-NetTCPConnection -State Listen -LocalPort $Port -OwningProcess $backend.Id -ErrorAction SilentlyContinue
            if ($listener) {
                $health = Invoke-RestMethod "$baseUrl/actuator/health" -TimeoutSec 2 -SkipHttpErrorCheck
                if ($health.status -eq 'UP') {
                    & $Check
                    return
                }
            }
            Start-Sleep -Milliseconds 250
        } while ((Get-Date) -lt $deadline)
        throw "测试后端未就绪。日志位于 $log"
    } finally {
        if (!$backend.HasExited) {
            Stop-Process -InputObject $backend
            $backend.WaitForExit()
        }
    }
}

$mutex = [Threading.Mutex]::new($false, 'TicketBooking-Foundation-Verify')
$locked = $false
try {
    try {
        $locked = $mutex.WaitOne(0)
    } catch [Threading.AbandonedMutexException] {
        $locked = $true
    }
    Assert-Condition $locked '已有一轮基础框架验证正在使用测试库。'

    Invoke-TicketBookingWithEnvironment -Settings $settings -Action {
        $identity = Invoke-TestQuery 'SELECT VERSION(), DATABASE();'
        Assert-Condition ($identity -match '^8\.4\.\d+\s+ticket_booking_test$') "测试库版本或库名不符。$identity"
        $buildStartedUtc = [datetime]::UtcNow
        Invoke-TicketBookingMaven -Goal 'package'
        Assert-QuotaIntegrationTestsRan $buildStartedUtc
        [void][IO.Directory]::CreateDirectory($logDirectory)

        Invoke-WithTestBackend -Stage 'verify-first' -Check {
            Test-ApiContract
            Test-SessionConstraints
            Test-SeedQuotaHistory
        }
        Write-Output '通过：场次响应、时间偏移、400/404、数据库读回与四项库表约束。'

        $history = Invoke-TestQuery 'SELECT COUNT(*) FROM flyway_schema_history WHERE success=1;'
        Assert-Condition ([int]$history -ge 2) '库表迁移或本地种子未应用。'
        Invoke-WithTestBackend -Stage 'verify-restart' -Check {
            Test-ApiContract
            Test-SeedQuotaHistory
            $after = Invoke-TestQuery 'SELECT COUNT(*) FROM flyway_schema_history WHERE success=1;'
            $sampleCount = Invoke-TestQuery "SELECT COUNT(*) FROM visit_sessions WHERE code='DEMO-AM-001';"
            Assert-Condition ($after -eq $history -and $sampleCount -eq '1') '重启后迁移记录或种子记录发生变化。'
        }
        Write-Output '通过：示例场次的期初和最新票额记录正确，重启后迁移记录和场次种子数保持一致。'
        Write-Output "验证日志位于 $logDirectory，文件前缀为 $runId"
    }
} finally {
    if ($locked) {
        $mutex.ReleaseMutex()
    }
    $mutex.Dispose()
}
