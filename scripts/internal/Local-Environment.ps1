# 本机/换机通用的路径与连接解析。所有与具体机器相关的值都可用环境变量覆盖，
# 覆盖不到的才退回原机器的约定，因此同一套脚本可以带到别的电脑上用。

function Get-TicketBookingSetting {
    param([Parameter(Mandatory)][string]$Name)
    $value = [Environment]::GetEnvironmentVariable($Name)
    if ([string]::IsNullOrWhiteSpace($value)) { return $null }
    return $value
}

function Get-TicketBookingMaven {
    $configured = Get-TicketBookingSetting 'TICKET_MAVEN'
    if ($configured) { return (Get-Command $configured -ErrorAction Stop).Source }
    foreach ($candidate in 'mvn17.cmd', 'mvn.cmd', 'mvn') {
        $found = Get-Command $candidate -ErrorAction SilentlyContinue
        if ($found) { return $found.Source }
    }
    throw '没有找到 Maven。请把 mvn 加入 PATH，或用 TICKET_MAVEN 指向它的完整路径。'
}

function Get-TicketBookingJava {
    $configured = Get-TicketBookingSetting 'TICKET_JAVA'
    if ($configured) { return (Get-Command $configured -ErrorAction Stop).Source }
    $localJdk = 'C:/AboutPATH/jdk-17/bin/java.exe'
    if (Test-Path -LiteralPath $localJdk -PathType Leaf) { return $localJdk }
    if ($env:JAVA_HOME) {
        $candidate = Join-Path $env:JAVA_HOME 'bin/java.exe'
        if (Test-Path -LiteralPath $candidate) { return $candidate }
    }
    $found = Get-Command 'java.exe' -ErrorAction SilentlyContinue
    if ($found) { return $found.Source }
    throw '没有找到 Java。请设置 JAVA_HOME，或用 TICKET_JAVA 指向 java.exe。'
}

function Assert-TicketBookingJava17 {
    param([Parameter(Mandatory)][string]$Java)

    $output = & $Java -version 2>&1 | ForEach-Object { "$_" }
    $line = $output | Select-Object -First 1
    if ($LASTEXITCODE -ne 0 -or "$line" -notmatch 'version "17(?:\.|")') {
        throw '请用 TICKET_JAVA 或 JAVA_HOME 指向 JDK 17，并确认 java -version 可以正常执行。'
    }
}

function Get-TicketBookingMysqlClient {
    $configured = Get-TicketBookingSetting 'TICKET_MYSQL'
    if ($configured) { return (Get-Command $configured -ErrorAction Stop).Source }
    $found = Get-Command 'mysql.exe' -ErrorAction SilentlyContinue
    if ($found) { return $found.Source }
    throw '没有找到 mysql 客户端。请把 MySQL 的 bin 目录加入 PATH，或用 TICKET_MYSQL 指向 mysql.exe。'
}

function Get-TicketBookingWeChatCli {
    $configured = Get-TicketBookingSetting 'TICKET_WECHAT_CLI'
    if ($configured) { return (Get-Command $configured -ErrorAction Stop).Source }
    $found = Get-Command 'wechatidecli.cmd' -ErrorAction SilentlyContinue
    if ($found) { return $found.Source }
    throw '没有找到微信开发者工具的 CLI。请把 wechatidecli.cmd 加入 PATH，或用 TICKET_WECHAT_CLI 指定。'
}

function Assert-TicketBookingLanAddress {
    param([Parameter(Mandatory)][string]$LanAddress)

    $address = $null
    if (![ipaddress]::TryParse($LanAddress, [ref]$address) -or
        $address.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork -or
        $address.ToString() -cne $LanAddress) {
        throw '请输入本机网卡的 IPv4 地址。'
    }
    $octets = $address.GetAddressBytes()
    $isPrivate = $octets[0] -eq 10 -or ($octets[0] -eq 172 -and $octets[1] -in 16..31) -or
        ($octets[0] -eq 192 -and $octets[1] -eq 168)
    if (!$isPrivate -or !(Get-NetIPAddress -AddressFamily IPv4 -IPAddress $LanAddress -ErrorAction SilentlyContinue)) {
        throw '局域网地址必须是当前分配给本机网卡的私有 IPv4 地址。'
    }
}

function Get-TicketBookingDatabaseSettings {
    param(
        [Parameter(Mandatory)]
        [ValidateSet('dev', 'test', 'demo')]
        [string]$Profile,
        [Parameter(Mandatory)]
        [ValidateRange(1, 65535)]
        [int]$Port,
        [string]$LanAddress
    )

    $listenAddress = '127.0.0.1'
    if ($LanAddress) {
        if ($Profile -ne 'demo') { throw '局域网联调请使用 -Profile demo。' }
        Assert-TicketBookingLanAddress $LanAddress
        $listenAddress = $LanAddress
    }

    $dbHost = Get-TicketBookingSetting 'TICKET_DB_HOST'
    if (!$dbHost) { $dbHost = '127.0.0.1' }
    $dbPort = Get-TicketBookingSetting 'TICKET_DB_PORT'
    if (!$dbPort) { $dbPort = '3306' }
    if ($dbHost -notmatch '^[a-zA-Z0-9.-]+$' -or $dbPort -notmatch '^[0-9]{1,5}$' -or
        [int]$dbPort -lt 1 -or [int]$dbPort -gt 65535) {
        throw '请提供有效的数据库主机名和端口。'
    }
    if ($Profile -ne 'dev' -and ($dbHost -ne '127.0.0.1' -or $dbPort -ne '3306')) {
        throw '现有测试、演示脚本需要使用 127.0.0.1:3306。开发模式可指定其他数据库地址。'
    }

    $envUser = Get-TicketBookingSetting 'TICKET_DB_USER'
    $envPassword = Get-TicketBookingSetting 'TICKET_DB_PASSWORD'
    if ([bool]$envUser -ne [bool]$envPassword) {
        throw '请同时提供 TICKET_DB_USER 和 TICKET_DB_PASSWORD。'
    }
    if ($envUser) {
        $dbUser = $envUser
        $dbPassword = $envPassword
    } else {
        $credentialPath = Join-Path $env:LOCALAPPDATA "TicketBooking/mysql84/credentials-$Profile.xml"
        if (!(Test-Path -LiteralPath $credentialPath)) {
            throw ("没有找到数据库凭据。请设置 TICKET_DB_USER 与 TICKET_DB_PASSWORD，" +
                "或在 $credentialPath 放置 PSCredential 文件。")
        }
        $credential = Import-Clixml -LiteralPath $credentialPath
        if ($credential -isnot [PSCredential]) {
            throw "数据库凭据文件格式不正确。路径为 $credentialPath"
        }
        $dbUser = $credential.UserName
        $dbPassword = $credential.GetNetworkCredential().Password
    }

    $databaseName = if ($Profile -eq 'demo') { 'ticket_booking_demo_initial' } else { "ticket_booking_$Profile" }
    $springProfiles = if ($Profile -eq 'demo') { 'local,demo' } else { 'local' }
    @{
        TICKET_DB_URL = "jdbc:mysql://${dbHost}:${dbPort}/$databaseName"
        TICKET_DB_USER = $dbUser
        TICKET_DB_PASSWORD = $dbPassword
        SPRING_PROFILES_ACTIVE = $springProfiles
        SERVER_ADDRESS = $listenAddress
        SERVER_PORT = "$Port"
    }
}

function Invoke-TicketBookingWithEnvironment {
    param(
        [Parameter(Mandatory)]
        [hashtable]$Settings,
        [Parameter(Mandatory)]
        [scriptblock]$Action
    )

    $prior = @{}
    try {
        foreach ($key in $Settings.Keys) {
            $prior[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
            [Environment]::SetEnvironmentVariable($key, $Settings[$key], 'Process')
        }
        & $Action
    } finally {
        foreach ($key in $prior.Keys) {
            [Environment]::SetEnvironmentVariable($key, $prior[$key], 'Process')
        }
    }
}

function Get-TicketBookingPomPath {
    $configured = Get-TicketBookingSetting 'TICKET_POM'
    if ($configured) { return (Resolve-Path -LiteralPath $configured -ErrorAction Stop).Path }
    $candidates = @()
    if ($PSScriptRoot) { $candidates += (Join-Path $PSScriptRoot '../../server/pom.xml') }
    $candidates += @(
        (Join-Path (Get-Location) 'server/pom.xml'),
        (Join-Path (Get-Location) '../server/pom.xml'),
        (Join-Path (Get-Location) 'scripts/../server/pom.xml')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) { return (Resolve-Path -LiteralPath $candidate).Path }
    }
    throw '找不到 server/pom.xml。请从仓库根目录或 scripts 目录运行，或用 TICKET_POM 指定。'
}

function Invoke-TicketBookingMaven {
    param(
        [Parameter(Mandatory)]
        [string]$Goal
    )

    $maven = Get-TicketBookingMaven
    $arguments = @('-B', '-ntp')
    $repository = Get-TicketBookingSetting 'TICKET_MAVEN_REPO'
    if (!$repository -and (Test-Path -LiteralPath 'C:/AboutPATH/maven-repo' -PathType Container)) {
        $repository = 'C:/AboutPATH/maven-repo'
    }
    if ($repository) { $arguments += "-Dmaven.repo.local=$repository" }
    $arguments += @('-f', (Get-TicketBookingPomPath), $Goal)
    $java = Get-TicketBookingJava
    Assert-TicketBookingJava17 $java
    $jdk = Split-Path -Parent (Split-Path -Parent $java)
    Invoke-TicketBookingWithEnvironment -Settings @{ JAVA_HOME = $jdk } -Action {
        & $maven @arguments
        if ($LASTEXITCODE -ne 0) {
            throw "Maven 的 $Goal 步骤失败，退出码 $LASTEXITCODE。"
        }
    }
}
