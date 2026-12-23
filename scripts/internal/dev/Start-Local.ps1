[CmdletBinding()]
param(
    [ValidateSet('dev', 'test', 'demo')]
    [string]$Profile = 'dev',
    [ValidateRange(1, 65535)]
    [int]$Port = 8080,
    [string]$LanAddress,
    [string]$AdminCredentialFile
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../Local-Environment.ps1')

$settings = Get-TicketBookingDatabaseSettings -Profile $Profile -Port $Port -LanAddress $LanAddress
if ($AdminCredentialFile) {
    $admin = Import-Clixml -LiteralPath $AdminCredentialFile
    if ($admin -isnot [PSCredential]) {
        throw '管理员配置需要由 Windows 保存的 PSCredential 文件。'
    }
    $settings['TICKET_ADMIN_USERNAME'] = $admin.UserName
    $settings['TICKET_ADMIN_PASSWORD'] = $admin.GetNetworkCredential().Password
}
Write-Output "场次查询地址：http://$($settings['SERVER_ADDRESS']):$Port/api/v1/sessions/DEMO-AM-001"
Invoke-TicketBookingWithEnvironment -Settings $settings -Action {
    Invoke-TicketBookingMaven -Goal 'org.springframework.boot:spring-boot-maven-plugin:run'
}
