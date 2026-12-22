#requires -Version 5.1
<#
.SYNOPSIS
只保护 Windows 宿主上一个实测 WLAN IPv4 的 TCP/9200，不是每进程 ACL。所有本机进程均可能访问或代理该端口。
.DESCRIPTION
Check 只读；Install/Remove 必须在已提升权限的终端显式执行。默认拒绝、强主机接收、非自身源阻断、无线入站防伪造缺一不可。
成功仅证明当前宿主策略，不证明自连可用、Docker 发布正确或容器内 ES 隔离。发布者须另验唯一精确绑定、无通配/IPv6 暴露及真实自连。
管理操作不得与发布、Docker 启停、接口或策略变更并发；Remove 前先回滚发布。策略或地址改变后必须重新检查。
.EXAMPLE
.\r01-es-localhost-firewall.ps1 -Action Check -Address $measuredIPv4
#>
[CmdletBinding(PositionalBinding=$false)]
param([string]$Action, [string]$Address)
Set-StrictMode -Version 3
$ErrorActionPreference = 'Stop'
$group = 'BkAgent.R01.EsLocalhost.v1'
$marker = 'Managed by r01-es-localhost-firewall.ps1/v1'
$reason = 'UNSUPPORTED_HOST'

function Deny([string]$code) { $script:reason = $code; throw 'Policy refused' }
function Confirm-Address([string]$value) {
    if ([string]::IsNullOrWhiteSpace($value)) { Deny 'EXPLICIT_ADDRESS_REQUIRED' }
    $ip = $null
    if (![ipaddress]::TryParse($value,[ref]$ip) -or $ip.AddressFamily -ne 'InterNetwork' -or
        $ip.ToString() -cne $value -or $value -notmatch '^(10\.|172\.(1[6-9]|2[0-9]|3[01])\.|192\.168\.)') { Deny 'ADDRESS_NOT_CANONICAL_RFC1918' }
}
function Get-Complement([ipaddress]$ip) {
    $bytes = $ip.GetAddressBytes(); [array]::Reverse($bytes)
    $n = [BitConverter]::ToUInt32($bytes,0)
    $ends = foreach ($v in (($n - 1), ($n + 1))) {
        $b = [BitConverter]::GetBytes([uint32]$v); [array]::Reverse($b); $b -join '.'
    }
    "0.0.0.0-$($ends[0])"; "$($ends[1])-255.255.255.255"
}
function Confirm-Network {
    $script:reason = 'CANNOT_READ_WLAN_TOPOLOGY'
    $nics = @(Get-NetAdapter -Physical -IncludeHidden | Where-Object { $_.Status -eq 'Up' -and $_.HardwareInterface -eq $true -and
        $_.Virtual -eq $false -and $_.InterfaceType -eq 71 -and $_.NdisPhysicalMedium -in @(1,9) })
    if ($nics.Count -ne 1) { Deny 'EXPECTED_ONE_ACTIVE_HARDWARE_WIFI' }
    $idx = $nics[0].InterfaceIndex
    $ipArgs = @{AddressFamily='IPv4'; PolicyStore='ActiveStore'; IncludeAllCompartments=$true}
    $routes = @(Get-NetRoute @ipArgs -DestinationPrefix '0.0.0.0/0')
    if ($routes.Count -ne 1 -or $routes[0].State -ne 'Alive' -or $routes[0].InterfaceIndex -ne $idx -or
        $routes[0].NextHop -eq '0.0.0.0') { Deny 'EXPECTED_ONE_WIFI_DEFAULT_ROUTE' }
    $ips = @(Get-NetIPAddress @ipArgs)
    $owned = @($ips | Where-Object { $_.InterfaceIndex -eq $idx -and $_.AddressState -eq 'Preferred' })
    if ($owned.Count -ne 1 -or $owned[0].IPAddress -cne $Address -or $owned[0].SkipAsSource -ne $false -or
        $owned[0].Type -ne 'Unicast' -or @($ips | Where-Object IPAddress -eq $Address).Count -ne 1) { Deny 'ADDRESS_NOT_UNIQUE_PREFERRED_WIFI_SOURCE' }
    # 所有接口都必须拒绝跨接口弱主机接收，否则仅阻断无线投递不能防伪造来源。
    $ifs = @(Get-NetIPInterface @ipArgs)
    if (@($ifs | Where-Object { $_.InterfaceIndex -eq $idx -and $_.ConnectionState -eq 'Connected' }).Count -ne 1 -or
        @($ifs | Where-Object { $_.WeakHostReceive -ne 'Disabled' -or $_.WeakHostSend -ne 'Disabled' -or $_.Forwarding -ne 'Disabled' }).Count) { Deny 'STRONG_HOST_REQUIRED' }
    $self = @(Find-NetRoute -RemoteIPAddress $Address)
    if ($self.Count -ne 2 -or $self[0].IPAddress -cne $Address -or $self[1].DestinationPrefix -cne "$Address/32" -or
        $self[1].NextHop -ne '0.0.0.0' -or $self[0].InterfaceIndex -ne $idx -or $self[1].InterfaceIndex -ne $idx) { Deny 'NO_LOCAL_SELF_ROUTE' }
}
function Confirm-Policy($rules) {
    $script:reason = 'CANNOT_READ_EFFECTIVE_FIREWALL_POLICY'
    if (@(Get-Service BFE,MpsSvc | Where-Object Status -eq Running).Count -ne 2) { Deny 'FIREWALL_SERVICE_NOT_RUNNING' }
    $policy = New-Object -ComObject HNetCfg.FwPolicy2
    if ($policy.LocalPolicyModifyState -ne 0 -or $policy.CurrentProfileTypes -notin (1..7)) { Deny 'UNSUPPORTED_EFFECTIVE_POLICY' }
    if (@(Get-CimInstance -Namespace root/SecurityCenter2 -ClassName FirewallProduct).Count) { Deny 'THIRD_PARTY_FIREWALL_UNSUPPORTED' }
    $profiles = @(Get-NetFirewallProfile -PolicyStore ActiveStore)
    if (($profiles.Name | Sort-Object) -join ',' -cne 'Domain,Private,Public') { Deny 'INCOMPLETE_FIREWALL_PROFILES' }
    foreach ($p in $profiles) {
        if ("$($p.Enabled)" -ne 'True' -or $p.DefaultInboundAction -ne 'Block' -or "$($p.AllowInboundRules)" -ne 'True' -or
            "$($p.AllowLocalFirewallRules)" -ne 'True' -or $p.DisabledInterfaceAliases) { Deny 'PROFILE_NOT_ENFORCING_LOCAL_INBOUND_BLOCK_POLICY' }
    }
    # 经身份验证的覆盖规则优先于显式 Block；无法关联安全过滤器也不视为无覆盖。
    $script:reason = 'CANNOT_VERIFY_BYPASS_FILTERS'
    $security = @{}
    foreach ($f in Get-NetFirewallSecurityFilter -PolicyStore ActiveStore -All) { $security.Add($f.InstanceID,$f) }
    if (!$rules -or !$security.Count) { Deny 'INCOMPLETE_FIREWALL_INVENTORY' }
    foreach ($r in $rules) {
        if ("$($r.Enabled)" -eq 'False' -or $r.Direction -eq 'Outbound') { continue }
        if ("$($r.Enabled)" -ne 'True' -or $r.Direction -ne 'Inbound' -or $r.Action -notin @('Block','Allow') -or
            !$security.ContainsKey($r.Name)) { Deny 'UNSUPPORTED_INBOUND_RULE' }
        if ("$($security[$r.Name].OverrideBlockRules)" -ne 'False') { Deny 'AUTHENTICATED_BYPASS_OR_UNKNOWN_OVERRIDE' }
    }
}
function Confirm-Fields($obj, $fields, $code) {
    foreach ($key in $fields.Keys) {
        $actual = @($obj.$key | Sort-Object); $expected = @($fields[$key] | Sort-Object)
        if ($actual.Count -ne $expected.Count) { Deny $code }
        for ($i=0; $i -lt $expected.Count; $i++) { if ("$($actual[$i])" -cne "$($expected[$i])") { Deny $code } }
    }
}
function Confirm-Rule($rule,$spec,$store) {
    $script:reason = 'CANNOT_VERIFY_OWNED_RULE_FILTERS'
    Confirm-Fields $rule @{Name=$spec.Name; DisplayName=$spec.Name; Group=$group; Description=$marker; Enabled='True';
        Action='Block'; Direction='Inbound'; Profile='Any'; EdgeTraversalPolicy='Block'; LooseSourceMapping='False'; LocalOnlyMapping='False';
        PolicyStoreSourceType='Local'; PolicyStoreSource='PersistentStore'} 'RULE_OWNERSHIP_OR_SCOPE_MISMATCH'
    if ($rule.Owner -or $rule.Platform -or $rule.PackageFamilyName -or $rule.PolicyAppId -or $rule.RemoteDynamicKeywordAddresses) { Deny 'UNSUPPORTED_RULE_CONDITIONS' }
    if ($store -eq 'ActiveStore' -and ($rule.PrimaryStatus -ne 'OK' -or $rule.EnforcementStatus -notcontains 'Enforced' -or
        @($rule.EnforcementStatus | Where-Object { $_ -notin @('Enforced','ProfileInactive') }).Count)) { Deny 'RULE_NOT_ENFORCED' }
    $filters = @{
        Address=@{LocalAddress=$Address; RemoteAddress=$spec.RemoteAddress}; Port=@{Protocol='TCP';LocalPort='9200';RemotePort='Any';IcmpType='Any';DynamicTransport='Any'};
        Interface=@{InterfaceAlias='Any'}; InterfaceType=@{InterfaceType=$spec.InterfaceType}; Application=@{Program='Any'}; Service=@{Service='Any'};
        Security=@{LocalUser='Any';RemoteUser='Any';RemoteMachine='Any';Authentication='NotRequired';Encryption='NotRequired';OverrideBlockRules='False'}
    }
    foreach ($kind in $filters.Keys) {
        $code = 'RULE_FILTER_MISMATCH_' + $kind.ToUpperInvariant()
        $f = @(& "Get-NetFirewall${kind}Filter" -AssociatedNetFirewallRule $rule -PolicyStore $store)
        if ($f.Count -ne 1 -or $f[0].InstanceID -cne $spec.Name -or $f[0].IsNegated -or ($kind -eq 'Application' -and $f[0].Package)) { Deny $code }
        Confirm-Fields $f[0] $filters[$kind] $code
    }
}
function Read-ManagedRules($active,$specs,[switch]$AllowMissing) {
    $script:reason = 'CANNOT_READ_PERSISTENT_RULES'
    $local = @(Get-NetFirewallRule -PolicyStore PersistentStore -Name "$group.*")
    foreach ($spec in $specs) {
        $l = @($local | Where-Object Name -eq $spec.Name); $a = @($active | Where-Object Name -eq $spec.Name)
        if (!$l.Count -and !$a.Count -and $AllowMissing) { continue }
        if (!$l.Count -and !$a.Count) { Deny ('MISSING_' + $spec.Name.Split('.')[-1].ToUpperInvariant() + '_RULE') }
        if ($l.Count -ne 1 -or $a.Count -ne 1) { Deny 'RULE_SHADOWED_OR_NOT_ACTIVE' }
        Confirm-Rule $l[0] $spec 'PersistentStore'; Confirm-Rule $a[0] $spec 'ActiveStore'; $spec.Name
    }
}
function Confirm-NoListener {
    $script:reason = 'CANNOT_VERIFY_TCP_LISTENERS'
    # 枚举全部监听而非吞掉按端口查询的错误；通配、IPv6 非回环和其他网卡都不安全。
    if (@(Get-NetTCPConnection -State Listen | Where-Object { $_.LocalPort -eq 9200 -and $_.LocalAddress -notin @('127.0.0.1','::1') }).Count) { Deny 'NONLOOPBACK_9200_LISTENER' }
}
function Confirm-PortBindings([string]$json) {
    if ($json -ceq 'null') { return }
    if ($json -notmatch '^\s*\{') { Deny 'UNSUPPORTED_DOCKER_BINDINGS' }
    $ports = ConvertFrom-Json -InputObject $json
    if ($null -eq $ports -or $ports -isnot [pscustomobject]) { Deny 'UNSUPPORTED_DOCKER_BINDINGS' }
    foreach ($p in $ports.PSObject.Properties) {
        if ($p.Name -notmatch '^\d+/(tcp|udp|sctp)$') { Deny 'UNSUPPORTED_DOCKER_BINDINGS' }
        if ($p.Name -notlike '*/tcp' -or $null -eq $p.Value) { continue }
        if ($p.Value -isnot [array] -or !$p.Value.Count) { Deny 'UNSUPPORTED_DOCKER_BINDINGS' }
        foreach ($bind in $p.Value) {
            if ($bind.HostIp -cin @('127.0.0.1','::1')) { continue }
            # 空主机端口/范围可能在容器重启后再次发布 9200；不确定即拒绝移除。
            if ($bind.HostPort -notmatch '^(\d{1,5})(?:-(\d{1,5}))?$') { Deny 'UNSUPPORTED_DOCKER_PORT_ALLOCATION' }
            $lo = [int]$Matches[1]; $hi = if ($Matches[2]) { [int]$Matches[2] } else { $lo }
            if ($lo -lt 1 -or $hi -gt 65535 -or $hi -lt $lo -or ($lo -le 9200 -and $hi -ge 9200)) { Deny 'DOCKER_MAY_REPUBLISH_9200' }
        }
    }
}
function Confirm-Unpublished {
    Confirm-NoListener
    $script:reason = 'CANNOT_VERIFY_LOCAL_DOCKER_DESKTOP'
    $docker = Join-Path ([Environment]::GetFolderPath('ProgramFiles')) 'Docker\Docker\resources\bin\docker.exe'
    $pipe = 'npipe:////./pipe/dockerDesktopLinuxEngine'
    $fmt = '{{.OSType}}|{{.Swarm.LocalNodeState}}|{{.ID}}'
    $engine = & $docker --host $pipe info --format $fmt 2>$null
    if ($LASTEXITCODE -or $engine -notmatch '^linux\|inactive\|[0-9a-f-]{36}$') { Deny 'UNSUPPORTED_DOCKER_ENGINE_OR_SWARM' }
    $default = & $docker --host 'npipe:////./pipe/docker_engine' info --format $fmt 2>$null
    if ($LASTEXITCODE -or $engine -cne $default) { Deny 'AMBIGUOUS_DOCKER_ENGINE' }
    $ids = @(& $docker --host $pipe container ls -a -q --no-trunc 2>$null)
    if ($LASTEXITCODE) { Deny 'CANNOT_LIST_ALL_DOCKER_CONTAINERS' }
    $fmt = '{{.Id}}|{{.HostConfig.NetworkMode}}|{{.HostConfig.PublishAllPorts}}|{{json .HostConfig.PortBindings}}|{{json .NetworkSettings.Ports}}'
    foreach ($id in $ids) {
        if ($id -cnotmatch '^[0-9a-f]{64}$') { Deny 'INVALID_DOCKER_INVENTORY' }
        $line = & $docker --host $pipe container inspect --format $fmt $id 2>$null
        if ($LASTEXITCODE -or !$line) { Deny 'CANNOT_INSPECT_DOCKER_CONTAINER' }
        $f = $line -split '\|'
        if ($f.Count -ne 5 -or $f[0] -cne $id -or $f[1] -in @('','host') -or $f[2] -cne 'false') { Deny 'UNSUPPORTED_DOCKER_PUBLISH_MODE' }
        Confirm-PortBindings $f[3]; Confirm-PortBindings $f[4]
    }
    Confirm-NoListener
}

$result = [ordered]@{ready=$false; address=$null; port=9200; action=$null; reason=$null}
try {
    if ($Action -cnotin @('Check','Install','Remove')) { Deny 'ACTION_REQUIRED_CHECK_INSTALL_REMOVE' }
    $result.action = $Action; Confirm-Address $Address; $result.address = $Address
    if ($env:OS -ne 'Windows_NT') { Deny 'WINDOWS_REQUIRED' }
    if ($Action -ne 'Check') {
        $principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
        if (!$principal.IsInRole([Security.Principal.WindowsBuiltinRole]::Administrator)) { Deny 'ALREADY_ELEVATED_POWERSHELL_REQUIRED' }
    }
    $specs = @(@{Name="$group.NonSelf"; RemoteAddress=@(Get-Complement $Address); InterfaceType='Any'},
        @{Name="$group.WireIngress"; RemoteAddress=$Address; InterfaceType='Wireless'})
    # 第二条只阻断从无线接口投递的同源报文；不创建 Allow，也不把来源 IP 当成主机身份证明。
    if ($Action -ne 'Remove') { Confirm-Network }
    $reason = 'CANNOT_READ_ACTIVE_RULES'; $active = @(Get-NetFirewallRule -All -PolicyStore ActiveStore -TracePolicyStore)
    if ($Action -ne 'Remove') { Confirm-Policy $active }
    $owned = @(Read-ManagedRules $active $specs -AllowMissing:($Action -ne 'Check'))
    if ($Action -eq 'Install') {
        foreach ($spec in $specs) {
            if ($owned -contains $spec.Name) { continue }
            Confirm-NoListener; $reason = 'CANNOT_CREATE_OWNED_BLOCK_RULE'
            $null = New-NetFirewallRule @spec -DisplayName $spec.Name -Group $group -Description $marker -PolicyStore PersistentStore `
                -Direction Inbound -Action Block -Enabled True -Profile Any -EdgeTraversalPolicy Block -LocalAddress $Address -Protocol TCP -LocalPort 9200
        }
        # 失败时保留已创建的阻断规则，绝不因补偿操作打开端口。下次 Install 可补齐缺项。
        Confirm-Network; $active = @(Get-NetFirewallRule -All -PolicyStore ActiveStore -TracePolicyStore)
        Confirm-Policy $active; $null = Read-ManagedRules $active $specs
    } elseif ($Action -eq 'Remove') {
        # DHCP 已变化时仍可用原地址清理，但只接受两库中均已验真的原规则，且必须先撤销发布。
        Confirm-Unpublished
        foreach ($name in $owned) { $reason = 'CANNOT_REMOVE_OWNED_RULE'; Remove-NetFirewallRule -Name $name -PolicyStore PersistentStore -Confirm:$false }
        foreach ($store in 'PersistentStore','ActiveStore') {
            if (@(Get-NetFirewallRule -Name "$group.*" -PolicyStore $store | Where-Object { $_.Name -in $specs.Name }).Count) { Deny 'RULE_REMOVAL_NOT_CONFIRMED' }
        }
    }
    $result.ready = $Action -ne 'Remove'; $result.reason = 'OK'; $exitCode = 0
} catch { $result.reason = $reason; $exitCode = 1 }
$result | ConvertTo-Json -Compress
exit $exitCode
