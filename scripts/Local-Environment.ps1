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

    $credentialPath = Join-Path $env:LOCALAPPDATA "TicketBooking/mysql84/credentials-$Profile.xml"
    $credential = Import-Clixml -LiteralPath $credentialPath
    if ($credential -isnot [PSCredential]) {
        throw "数据库凭据文件格式不正确。路径为 $credentialPath"
    }

    @{
        TICKET_DB_URL = "jdbc:mysql://127.0.0.1:3306/ticket_booking_$Profile"
        TICKET_DB_USER = $credential.UserName
        TICKET_DB_PASSWORD = $credential.GetNetworkCredential().Password
        SPRING_PROFILES_ACTIVE = 'local'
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

function Invoke-TicketBookingMaven {
    param(
        [Parameter(Mandatory)]
        [string]$Goal
    )

    $maven = Get-Command 'mvn17.cmd' -ErrorAction Stop
    $pom = Join-Path $PSScriptRoot '../server/pom.xml'
    & $maven.Source -B -ntp '-Dmaven.repo.local=C:/AboutPATH/maven-repo' -f $pom $Goal
    if ($LASTEXITCODE -ne 0) {
        throw "Maven 的 $Goal 步骤失败，退出码 $LASTEXITCODE。"
    }
}
