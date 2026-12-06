#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string]$LanAddress,
    [ValidateRange(1, 65535)]
    [int]$Port = 8080,
    [ValidateRange(1, 65535)]
    [int]$AdminPort = 5173
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Local-Environment.ps1')
$demoSettings = Get-TicketBookingDatabaseSettings -Profile demo -Port $Port -LanAddress $LanAddress
$mysql = (Get-Command mysql.exe -ErrorAction Stop).Source
$sessionPath = '/api/v1/sessions/DEMO-AM-001'
$miniUrl = "http://${LanAddress}:$Port$sessionPath"
$adminUrl = "http://127.0.0.1:$AdminPort$sessionPath"

function Invoke-DemoQuery([string]$Sql) {
    $rows = $Sql | & $mysql --protocol=TCP -h 127.0.0.1 -P 3306 -u $demoSettings.TICKET_DB_USER --database=ticket_booking_demo --batch --skip-column-names --default-character-set=utf8mb4
    if ($LASTEXITCODE -ne 0) { throw '演示库查询失败。' }
    $rows
}

function Assert-M0SessionName([string]$Url, [string]$ExpectedName) {
    $session = Invoke-RestMethod $Url -NoProxy -TimeoutSec 5
    if ($session.code -ne 'DEMO-AM-001' -or $session.attractionName -cne $ExpectedName) {
        throw "接口 $Url 未返回场次 DEMO-AM-001 及预期的景区名称。"
    }
}

Invoke-TicketBookingWithEnvironment -Settings @{MYSQL_PWD = $demoSettings.TICKET_DB_PASSWORD} -Action {
    $originalHex = Invoke-DemoQuery "SELECT HEX(name) FROM attractions WHERE code='QINGLAN';"
    if ($originalHex -notmatch '\A(?:[A-F0-9]{2})+\z') { throw '未能读取演示景区名称。' }

    $original = [Text.Encoding]::UTF8.GetString([Convert]::FromHexString($originalHex))
    Assert-M0SessionName $miniUrl $original
    Assert-M0SessionName $adminUrl $original

    $temporary = '双端验收景区 ' + (Get-Date -Format 'HHmmss')
    $temporaryHex = [Convert]::ToHexString([Text.Encoding]::UTF8.GetBytes($temporary))
    $changed = $false
    try {
        $changedRows = Invoke-DemoQuery "UPDATE attractions SET name=CONVERT(0x$temporaryHex USING utf8mb4) WHERE code='QINGLAN' AND HEX(name)='$originalHex'; SELECT ROW_COUNT();"
        if ($changedRows -ne '1') { throw '景区名称已被其他操作更改，本轮验收未写入。' }
        $changed = $true

        Assert-M0SessionName $miniUrl $temporary
        Assert-M0SessionName $adminUrl $temporary
        Write-Host "刷新浏览器和手机微信的 DEMO-AM-001 两个页面，核对景区名是否都为「$temporary」。"
        [void](Read-Host '采集两端结果后按 Enter 恢复演示库原名')
    } finally {
        if ($changed) {
            $restoredRows = Invoke-DemoQuery "UPDATE attractions SET name=CONVERT(0x$originalHex USING utf8mb4) WHERE code='QINGLAN' AND HEX(name)='$temporaryHex'; SELECT ROW_COUNT();"
            if ($restoredRows -ne '1') { throw "演示库原名「$original」未恢复。请核对景区 QINGLAN 的当前名称。" }
            Write-Host "已恢复演示库原名「$original」。"
        }
    }

    Assert-M0SessionName $miniUrl $original
    Assert-M0SessionName $adminUrl $original
    Write-Output "两个接口已读回原名「$original」。记录两端页面实测结果。"
}
