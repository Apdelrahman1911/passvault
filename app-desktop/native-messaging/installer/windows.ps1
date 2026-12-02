param([string]$Action, [string]$Target, [string]$Browser)
$ErrorActionPreference = 'Stop'
if ($Action -eq 'check-acl') {
    $acl = Get-Acl -LiteralPath $Target
    $trusted = @([Security.Principal.WindowsIdentity]::GetCurrent().User.Value, 'S-1-5-18', 'S-1-5-32-544',
        'S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464')
    if ($acl.GetOwner([Security.Principal.SecurityIdentifier]).Value -notin $trusted) { throw "Unsafe owner on $Target" }
    foreach ($rule in $acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])) {
        if ($rule.AccessControlType -eq 'Allow' -and $rule.IdentityReference.Value -notin $trusted -and
            ([int]$rule.FileSystemRights -band 0xD0156)) { throw "Unsafe write access on $Target" }
    }
    return
}
$vendor = @{chrome='Google\Chrome';edge='Microsoft\Edge';firefox='Mozilla'}[$Browser]
$key = "HKCU:\Software\$vendor\NativeMessagingHosts\com.passvault.native_messaging"
if (Test-Path -LiteralPath $key) {
    $existing = (Get-Item -LiteralPath $key).GetValue('')
    if ($existing -ne $Target) { throw "Foreign registration at $key" }
}
if ($Action -eq 'register') {
    New-Item -Path $key -Force | Out-Null
    Set-Item -LiteralPath $key -Value $Target
} elseif ($Action -eq 'remove' -and (Test-Path -LiteralPath $key)) {
    (Get-Item -LiteralPath $key).DeleteValue('')
    $entry = Get-Item -LiteralPath $key
    if ($entry.ValueCount -eq 0 -and $entry.SubKeyCount -eq 0) { Remove-Item -LiteralPath $key }
}
