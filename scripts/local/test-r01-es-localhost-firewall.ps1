#requires -Version 5.1
# 仅解析生产脚本并加载函数定义，不执行入口、不导入防火墙模块、不需要 Pester 或管理权限。
Set-StrictMode -Version 3
$ErrorActionPreference = 'Stop'
$errors = $null; $tokens = $null
$ast = [Management.Automation.Language.Parser]::ParseFile((Join-Path $PSScriptRoot 'r01-es-localhost-firewall.ps1'),[ref]$tokens,[ref]$errors)
if ($errors.Count) { throw 'PowerShell parser rejected firewall script' }
foreach ($f in $ast.FindAll({param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst]},$false)) { . ([scriptblock]::Create($f.Extent.Text)) }
function Assert($condition) { if (!$condition) { throw 'Assertion failed' } }
function Rejected([string]$expected,[scriptblock]$run) {
    $script:reason = ''; try { & $run } catch { if ($script:reason -ceq $expected) { return }; throw }
    throw "Refusal expected: $expected"
}
$Address = '10.0.1.0'; $group = 'offline'; $marker = 'marker'
Confirm-Address $Address
foreach ($ip in @('010.0.0.1','10.1','10.4294967295','127.0.0.1','192.0.2.1','172.32.0.1','::ffff:10.0.1.0','10.0.1.0 ')) {
    Rejected 'ADDRESS_NOT_CANONICAL_RFC1918' { Confirm-Address $ip }
}
Assert ((Get-Complement $Address) -join ',' -ceq '0.0.0.0-10.0.0.255,10.0.1.1-255.255.255.255')
Assert ((Get-Complement '172.31.255.255') -join ',' -ceq '0.0.0.0-172.31.255.254,172.32.0.0-255.255.255.255')

# 使用内存替身校验两库、不同来源、各类过滤器以及 Enforced 状态，不访问真实策略。
$spec = @{Name='offline.NonSelf'; RemoteAddress=@(Get-Complement $Address); InterfaceType='Any'}
$rule = [pscustomobject]@{Name=$spec.Name;DisplayName=$spec.Name;Group=$group;Description=$marker;Enabled='True';Action='Block';Direction='Inbound';
    Profile='Any';EdgeTraversalPolicy='Block';LooseSourceMapping=$false;LocalOnlyMapping=$false;PolicyStoreSourceType='Local';PolicyStoreSource='PersistentStore';
    Owner=$null;Platform=@();PackageFamilyName=$null;PolicyAppId=$null;RemoteDynamicKeywordAddresses=@();PrimaryStatus='OK';EnforcementStatus=@('ProfileInactive','Enforced')}
$mock = @{
    Address=@{LocalAddress=$Address;RemoteAddress=$spec.RemoteAddress}; Port=@{Protocol='TCP';LocalPort='9200';RemotePort='Any';IcmpType='Any';DynamicTransport='Any'};
    Interface=@{InterfaceAlias='Any'};InterfaceType=@{InterfaceType='Any'};Application=@{Program='Any';Package=$null};Service=@{Service='Any'};
    Security=@{LocalUser='Any';RemoteUser='Any';RemoteMachine='Any';Authentication='NotRequired';Encryption='NotRequired';OverrideBlockRules=$false}
}
foreach ($kind in $mock.Keys) {
    $mock[$kind].InstanceID=$spec.Name; $mock[$kind].IsNegated=$null
    Set-Item "function:Get-NetFirewall${kind}Filter" ([scriptblock]::Create("param(`$AssociatedNetFirewallRule,`$PolicyStore); Assert (`$PolicyStore -eq `$store); [pscustomobject]`$mock['$kind']"))
}
$localRules = @($rule)
function Get-NetFirewallRule($PolicyStore,$Name) { Assert ($PolicyStore -ceq 'PersistentStore'); $localRules }
Assert ((Read-ManagedRules @($rule) @($spec)) -ceq $spec.Name)
foreach ($t in @('Address LocalAddress Any','Address RemoteAddress Any','Port RemotePort 9200','Port Protocol UDP','Port LocalPort Any','Port DynamicTransport RPC',
    'Interface InterfaceAlias WLAN','InterfaceType InterfaceType Wireless','Service Service WinRM','Application Program System','Application Package SID',
    'Security OverrideBlockRules True','Security LocalUser SID','Address IsNegated True')) {
    $k,$p,$bad = $t.Split(' '); $save=$mock[$k][$p]; $mock[$k][$p]=$bad
    Rejected ('RULE_FILTER_MISMATCH_' + $k.ToUpperInvariant()) { Confirm-Rule $rule $spec 'ActiveStore' }; $mock[$k][$p]=$save
}
$mock.Address.RemoteAddress=@($spec.RemoteAddress[0]); Rejected 'RULE_FILTER_MISMATCH_ADDRESS' { Confirm-Rule $rule $spec 'ActiveStore' }; $mock.Address.RemoteAddress=$spec.RemoteAddress
$rule.EnforcementStatus=@('ProfileInactive'); Rejected 'RULE_NOT_ENFORCED' { Confirm-Rule $rule $spec 'ActiveStore' }; $rule.EnforcementStatus='Enforced'
$rule.Description='not ours'; Rejected 'RULE_OWNERSHIP_OR_SCOPE_MISMATCH' { Read-ManagedRules @($rule) @($spec) -AllowMissing }; $rule.Description=$marker
$rule.PolicyStoreSource='GPO'; Rejected 'RULE_OWNERSHIP_OR_SCOPE_MISMATCH' { Confirm-Rule $rule $spec 'ActiveStore' }; $rule.PolicyStoreSource='PersistentStore'
$localRules=@(); Rejected 'RULE_SHADOWED_OR_NOT_ACTIVE' { Read-ManagedRules @($rule) @($spec) -AllowMissing }

# 不允许缺失或为真的覆盖标志；不可因某个配置档现在未激活而跳过其覆盖规则。
function Get-Service { foreach ($s in 'BFE','MpsSvc') { [pscustomobject]@{Name=$s; Status='Running'} } }
function New-Object($ComObject) { Assert ($ComObject -ceq 'HNetCfg.FwPolicy2'); [pscustomobject]@{LocalPolicyModifyState=0;CurrentProfileTypes=4} }
function Get-CimInstance($Namespace,$ClassName) { Assert ($ClassName -ceq 'FirewallProduct') }
function Get-NetFirewallProfile($PolicyStore) {
    Assert ($PolicyStore -eq 'ActiveStore')
    foreach ($n in 'Domain','Private','Public') { [pscustomobject]@{Name=$n;Enabled='True';DefaultInboundAction='Block';AllowInboundRules='True';AllowLocalFirewallRules=$merge;DisabledInterfaceAliases=$null} }
}
function Get-NetFirewallSecurityFilter($PolicyStore,[switch]$All) { Assert ($All -and $PolicyStore -ceq 'ActiveStore'); [pscustomobject]@{InstanceID=$rule.Name;OverrideBlockRules=$override} }
$merge='True'; $override=$false; $rule.Action='Allow'; Confirm-Policy @($rule)
foreach ($override in @($true,$null)) { Rejected 'AUTHENTICATED_BYPASS_OR_UNKNOWN_OVERRIDE' { Confirm-Policy @($rule) } }
$override=$false; $merge='NotConfigured'; Rejected 'PROFILE_NOT_ENFORCING_LOCAL_INBOUND_BLOCK_POLICY' { Confirm-Policy @($rule) }

function Get-NetTCPConnection($State) { Assert ($State -eq 'Listen'); [pscustomobject]@{LocalPort=9200; LocalAddress=$listening} }
foreach ($listening in '0.0.0.0','::',$Address) { Rejected 'NONLOOPBACK_9200_LISTENER' { Confirm-NoListener } }
foreach ($listening in '127.0.0.1','::1') { Confirm-NoListener }
foreach ($tuple in '0.0.0.0:9200',':9200','10.1.2.3:9199-9201') {
    $hostIP,$port=$tuple.Split(':'); $json=@{'1234/tcp'=@(@{HostIp=$hostIP;HostPort=$port})} | ConvertTo-Json -Compress
    Rejected 'DOCKER_MAY_REPUBLISH_9200' { Confirm-PortBindings $json }
}
Confirm-PortBindings '{"9200/tcp":[{"HostIp":"127.0.0.1","HostPort":"9200"}],"443/tcp":[{"HostIp":"0.0.0.0","HostPort":"443"}]}'
Rejected 'UNSUPPORTED_DOCKER_PORT_ALLOCATION' { Confirm-PortBindings '{"1234/tcp":[{"HostIp":"","HostPort":""}]}' }
Rejected 'UNSUPPORTED_DOCKER_BINDINGS' { Confirm-PortBindings '{"9200/tcp":[]}' }
'PASS: offline firewall policy, ownership, binding and PowerShell parser checks'
