#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^m5demo[a-z0-9]{4,12}$', Options='None')][string]$Database,
    [Parameter(Mandatory)][ValidateRange(33570,33599)][int]$Port,
    [Parameter(Mandatory)][ValidatePattern('^[A-Z0-9]{2,10}$', Options='None')][string]$Batch,
    [ValidateSet('All','Calendar','Order','Live')][string]$Scenario='All',
    [string]$Mysql='mysql.exe',
    [switch]$CalendarExample,
    [switch]$Apply,
    [string]$Digest
)
$ErrorActionPreference='Stop'
if ($CalendarExample -and $Scenario -notin 'All','Calendar') { throw '日历样例只适用于 All / Calendar' }
if (!$env:TICKET_DB_USER -or !$env:TICKET_DB_PASSWORD) { throw '缺少专库账号配置' }
function Invoke-DemoQuery([string]$Sql) {
    $previous = $env:MYSQL_PWD
    try {
        $env:MYSQL_PWD = $env:TICKET_DB_PASSWORD
        $Sql | & $Mysql --no-defaults --skip-reconnect --protocol=TCP "-h127.0.0.1" "-P$Port" "-u$env:TICKET_DB_USER" --default-character-set=utf8mb4 -N -B -r $Database
        if ($LASTEXITCODE) { throw '专库检查或 SQL 失败，未提交事务自动回滚' }
    } finally { $env:MYSQL_PWD=$previous }
}
$identity = @"
SELECT server_uuid FROM m5_demo_identity
 WHERE purpose='M5_DEMO_ONLY' AND server_uuid=@@server_uuid AND schema_name=DATABASE()
 AND DATABASE()='$Database' AND server_port=@@port AND @@port=$Port
 AND (SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success=1) IN (18,19,20,21,22,23)
 AND NOT EXISTS (SELECT 1 FROM flyway_schema_history WHERE success=0)
"@
$uuid=Invoke-DemoQuery $identity
if (!$uuid -or $uuid -notmatch '^[a-f0-9-]{36}$') { throw '实例、演示标记或迁移版本不符' }
$fmt='yyyy-MM-dd HH:mm:ss'
$clock=Invoke-DemoQuery "SELECT UTC_TIMESTAMP()+INTERVAL 8 HOUR"
$now=[datetime]::ParseExact($clock,$fmt,$null)
$anchor=$now.AddSeconds(-$now.Second).AddMinutes(1)
$prior=Invoke-DemoQuery "SELECT CONCAT_WS('|',scenario,anchor_at,digest) FROM m5_demo_batches WHERE batch='$Batch'"
if ($prior) {
    $scenarioSaved,$timeSaved,$hashSaved=$prior.Split('|')
    if ($scenarioSaved -cne $Scenario) { throw '同批参数不同，请使用新批次' }
    $anchor=[datetime]::ParseExact($timeSaved,$fmt,$null)
}
$day=$anchor.AddMinutes(-1).Date
$prefix="M5-$Batch-"
$rows=[Collections.Generic.List[object]]::new()
function Add-DemoSlot($Site,$Name,$Suffix,$From,$To,$Cutoff,$Capacity) {
    $rows.Add([ordered]@{site="$prefix$Site";name="$Name $Batch";code="$prefix$Site-$Suffix"
        start=$From.ToString($fmt);end=$To.ToString($fmt);cutoff=$Cutoff.ToString($fmt);capacity=$Capacity})
}
if ($Scenario -in 'Calendar','All') {
    foreach ($site in 'A','B') {
        foreach ($i in 0..13) {
            foreach ($h in 9,14) {
                $start=$day.AddDays($i).AddHours($h)
                $example=$CalendarExample -and $site -eq 'A' -and $i -eq 1
                $capacity=if (!$example) {20} elseif ($h -eq 9) {6} else {4}
                Add-DemoSlot $site $(if ($site -eq 'A') {'青岚山'} else {'云湖公园'}) "$i-$h" $start $start.AddHours(3) $start.AddMinutes(-5) $capacity
                if ($example -and $h -eq 14) { $rows[$rows.Count-1]['premiumFen']=2000 }
            }
        }
    }
    # X 在 D+1 无排期，D+2 上午售罄，下午已停售。
    $x=$day.AddDays(2)
    Add-DemoSlot X 例外景区 SOLD $x.AddHours(9) $x.AddHours(12) $x.AddHours(8) 0
    Add-DemoSlot X 例外景区 CLOSED $x.AddHours(14) $x.AddHours(17) $day 6
}
if ($Scenario -in 'Order','All') {
    $start=$day.AddDays(1).AddHours(10)
    Add-DemoSlot O 购票景区 BUY $start $start.AddHours(2) $start.AddMinutes(-5) 6
}
if ($Scenario -in 'Live','All') {
    Add-DemoSlot L 入园景区 LIVE $anchor.AddMinutes(15) $anchor.AddMinutes(75) $anchor.AddMinutes(10) 6
}
$manifest=ConvertTo-Json -Compress -Depth 5 -InputObject ([ordered]@{slots=$rows;ADULT=8000;STUDENT=5000;policy='FULL_REFUND_BEFORE_START'})
$stamp=$anchor.ToString($fmt)
$hash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes("$uuid|$Database|$Port|$Batch|$Scenario|$stamp|$manifest")))
if ($prior -and $hashSaved -cne $hash) { throw '已有清单参数或编号不一致' }
# 所有 SQL 值来自白名单、常量及服务端日期。清单转十六进制，避免命令行转义。
$hex=[Convert]::ToHexString([Text.Encoding]::UTF8.GetBytes($manifest))
$plan=@"
SET @manifest=CONVERT(0x$hex USING utf8mb4);
"@
$slots=@'
JSON_TABLE(@manifest,'$.slots[*]' COLUMNS(
 site VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin PATH '$.site', title VARCHAR(120) PATH '$.name', sc VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin PATH '$.code',
 st DATETIME PATH '$.start', en DATETIME PATH '$.end', cut DATETIME PATH '$.cutoff', cap INT PATH '$.capacity',
 premium INT PATH '$.premiumFen')) p
'@
$types="(SELECT 'ADULT' AS tc,'普通票' AS tn,8000 AS price UNION ALL SELECT 'STUDENT','学生票',5000) t"
$check=@"
SELECT DISTINCT CONCAT(p.sc,'/',COALESCE(t.code,'-')) FROM $slots
 LEFT JOIN attractions a ON a.code=p.site
 LEFT JOIN visit_sessions s ON s.code=p.sc
 LEFT JOIN session_ticket_types t ON s.id=t.session_id
 WHERE (a.id IS NOT NULL AND (@fresh OR BINARY a.name<>BINARY p.title))
 OR (s.id IS NOT NULL AND (a.id IS NULL OR s.attraction_id<>a.id OR s.starts_at<>p.st OR s.ends_at<>p.en
     OR s.sales_cutoff_at<>p.cut OR s.capacity<>p.cap))
 OR EXISTS(SELECT 1 FROM visit_sessions v WHERE v.attraction_id=a.id AND v.code<>p.sc AND v.starts_at<p.en AND v.ends_at>p.st)
 OR (t.id IS NOT NULL AND (t.code NOT IN ('ADULT','STUDENT') OR t.unit_price_fen<>IF(t.code='ADULT',8000,5000)+COALESCE(p.premium,0)
     OR t.name<>IF(t.code='ADULT','普通票','学生票') OR t.refund_policy_code<>'FULL_REFUND_BEFORE_START'
     OR t.refund_rule<>'开场前且全部未核销可整单全额退'))
"@
$fresh=[int](!$prior)
$conflicts=Invoke-DemoQuery "$plan SET @fresh=$fresh; $check;"
if ($conflicts) { throw "对象冲突，停止应用：$conflicts" }
$summary=[ordered]@{Database=$Database;Port=$Port;Batch=$Batch;Scenario=$Scenario;Beijing=$clock;Anchor=$stamp
    Slots=$rows.Count;Types=$rows.Count*2;Digest=$hash;Existing=[bool]$prior;Applied=$false;Manifest=$rows
    NextSale=($rows | Where-Object { $_.capacity -gt 0 -and $_.cutoff -gt $clock } | Sort-Object start | Select-Object -First 1).start}
if (!$Apply) { return [pscustomobject]$summary }
if ($Digest -cne $hash) { throw '预览摘要不同或已过期，请重新预览' }
# 单连接串行复核。断言失败使 mysql 批处理退出，关闭连接回滚。禁止 --force。
$result=Invoke-DemoQuery @"
$plan
SET TRANSACTION ISOLATION LEVEL SERIALIZABLE;
START TRANSACTION;
SET @guard=JSON_EXTRACT(IF(($identity) <=> '$uuid','true','invalid identity'),'$');
SET @fresh=NOT EXISTS(SELECT 1 FROM m5_demo_batches WHERE batch='$Batch' FOR UPDATE);
SET @guard=JSON_EXTRACT(IF((@fresh AND $fresh=1 AND DATE_FORMAT(UTC_TIMESTAMP()+INTERVAL 8 HOUR+INTERVAL 1 MINUTE,'%Y-%m-%d %H:%i:00')='$stamp')
 OR EXISTS(SELECT 1 FROM m5_demo_batches WHERE batch='$Batch' AND digest='$hash' AND manifest=CAST(@manifest AS JSON)),
 'true','expired preview'),'$');
SET @guard=JSON_EXTRACT(IF(NOT EXISTS($check),'true','conflict'),'$');
INSERT INTO m5_demo_batches SELECT '$Batch','$Scenario','$stamp','$hash',@manifest,UTC_TIMESTAMP(6) WHERE @fresh;
INSERT INTO attractions(code,name) SELECT DISTINCT site,title FROM $slots
 WHERE NOT EXISTS(SELECT 1 FROM attractions a WHERE a.code=p.site);
SET @a=ROW_COUNT();
INSERT INTO visit_sessions(code,attraction_id,starts_at,ends_at,sales_cutoff_at,capacity)
 SELECT sc,a.id,st,en,cut,cap FROM $slots JOIN attractions a ON a.code=site
 WHERE NOT EXISTS(SELECT 1 FROM visit_sessions s WHERE s.code=p.sc);
SET @s=ROW_COUNT();
INSERT INTO session_quota_events(session_id,event_kind,occurred_at_utc,capacity,reserved_count,sold_count,actor_ref,reason)
 SELECT s.id,'CREATED',UTC_TIMESTAMP(6),cap,0,0,'m5-demo','$Batch' FROM $slots JOIN visit_sessions s ON s.code=sc
 WHERE NOT EXISTS(SELECT 1 FROM session_quota_events e WHERE e.session_id=s.id) AND s.sold_count=0 AND s.reserved_count=0;
SET @e=ROW_COUNT();
INSERT INTO session_ticket_types(session_id,code,name,unit_price_fen,refund_rule,refund_policy_code)
 SELECT s.id,tc,tn,price+COALESCE(p.premium,0),'开场前且全部未核销可整单全额退','FULL_REFUND_BEFORE_START'
 FROM $slots JOIN visit_sessions s ON s.code=sc CROSS JOIN $types
 WHERE NOT EXISTS(SELECT 1 FROM session_ticket_types z WHERE z.session_id=s.id AND z.code=t.tc);
SET @t=ROW_COUNT();
SET @guard=JSON_EXTRACT(IF((SELECT COUNT(*) FROM $slots JOIN visit_sessions s ON s.code=sc
 JOIN attraction_controls c ON c.attraction_id=s.attraction_id JOIN session_quota_events e ON e.opening_session_id=s.id
 JOIN session_ticket_types tt ON tt.session_id=s.id)=$($rows.Count*2),'true','incomplete'),'$');
COMMIT;
SELECT CONCAT_WS(',',@a,@s,@e,@t);
"@
$summary.Applied=$true
$summary.Added=$result
[pscustomobject]$summary
