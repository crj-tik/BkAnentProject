<#
.SYNOPSIS
用生产 ES HC4 适配器验证只读链路；不启动 RAG，不调用模型，不写数据。
.EXAMPLE
.\host-es.ps1
仅验证 Windows 拒绝环回；EXPECTED_DENIAL 不代表 ES 请求成功。
.EXAMPLE
.\host-es.ps1 -ContainerControl
仅作对照：使用现有 r01 RAG 网络命名空间及同一镜像，不代表 Windows JVM 可用。
.EXAMPLE
.\host-es.ps1 -WindowsLive -ApprovedAddress $approvedIPv4 -InterfaceIndex $dedicatedIfIndex -Port $publishedPort -IsolationConfirmed
用户须独立确认专用内部交换机、已连来宾的访问边界以及 r01 ES 已有的精确发布。脚本无法发现或批准新的入口。
需要只读 Hyper-V 查询权限；物理外接交换机、共享 WSL、VPN、无法确认或未获批的接口一律拒绝。
.EXAMPLE
.\host-es.ps1 -WindowsGuarded
仅使用中央 check 已证实的本机防火墙及 r01 Docker 精确发布；不接受用户 URL、不发布服务。
#>
[CmdletBinding(DefaultParameterSetName='WindowsLoopback')]
param(
    [Parameter(Mandatory, ParameterSetName='ContainerControl')][switch]$ContainerControl,
    [Parameter(Mandatory, ParameterSetName='WindowsLive')][switch]$WindowsLive,
    [Parameter(Mandatory, ParameterSetName='WindowsGuarded')][switch]$WindowsGuarded,
    [Parameter(Mandatory, ParameterSetName='WindowsLive')][string]$ApprovedAddress,
    [Parameter(Mandatory, ParameterSetName='WindowsLive')][ValidateRange(1,2147483647)][int]$InterfaceIndex,
    [Parameter(Mandatory, ParameterSetName='WindowsLive')][ValidateRange(1,65535)][int]$Port,
    [Parameter(Mandatory, ParameterSetName='WindowsLive')][switch]$IsolationConfirmed,
    [Parameter(ParameterSetName='WindowsLive')][ValidateSet('http','https')][string]$Scheme = 'http'
)
$ErrorActionPreference = 'Stop'
$mode = $PSCmdlet.ParameterSetName
if ($env:OS -ne 'Windows_NT') { throw 'Requires a Windows host.' }
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
if ($mode -eq 'WindowsGuarded') {
    if (!$WindowsGuarded) { throw 'Guarded mode was not selected.' }
    & python.exe -I (Join-Path $root 'scripts\local\r01-host-rag.py') --guarded-es-probe
    if ($LASTEXITCODE -ne 0) { throw 'Guarded Windows ES probe refused or failed.' }
    return
}
$jar = Join-Path $root 'rag-service\target\rag-service-1.0.0-SNAPSHOT.jar'
$template = Join-Path $root 'nacos\rag-service.yaml'
$source = Join-Path $PSScriptRoot 'host-es\HostEsProbe.java'
$main = 'verification.hostes.HostEsProbe'
$dockerEndpoint = 'npipe:////./pipe/dockerDesktopLinuxEngine'
$esName = 'bk-rag-dev-r01-elasticsearch-1'
$ragName = 'bk-rag-dev-r01-rag-service-1'
$network = 'bk-rag-dev-r01_bk'

function Local-DockerFacts($format, $name) {
    # Windows PowerShell 5 的原生命令参数需要保留 Go 模板中的双引号。
    if ($PSVersionTable.PSVersion.Major -lt 7 -or $PSNativeCommandArgumentPassing -eq 'Legacy' -or !$PSNativeCommandArgumentPassing) {
        $format = $format.Replace('"','\"')
    }
    $value = & docker --host $dockerEndpoint inspect --type container --format $format $name
    if ($LASTEXITCODE -ne 0 -or !$value) { throw 'Could not verify the local Docker Desktop container.' }
    return $value
}
function Confirm-PrivateIPv4([string]$ip) {
    $addr = [ipaddress]::None
    if (![ipaddress]::TryParse($ip, [ref]$addr) -or $addr.AddressFamily -ne 'InterNetwork' -or
        $addr.ToString() -cne $ip -or $ip -notmatch '^(10\.|172\.(1[6-9]|2\d|3[01])\.|192\.168\.)') {
        throw 'Refusing a non-canonical or non-private IPv4 address.'
    }
}
function Confirm-WindowsEndpoint {
    if (!$WindowsLive -or !$IsolationConfirmed) { throw 'Independent isolation approval is required.' }
    Confirm-PrivateIPv4 $ApprovedAddress
    $nic = Get-NetAdapter -InterfaceIndex $InterfaceIndex
    # 仅接受已获批的专用 Hyper-V 宿主接口；虚拟接口标记本身不代表隔离已获证。
    if (!$nic.Virtual -or $nic.HardwareInterface -or $nic.Status -ne 'Up' -or
        $nic.InterfaceDescription -notlike 'Hyper-V Virtual Ethernet Adapter*' -or $nic.Name -match 'WSL|Default Switch|VPN') {
        throw 'Refusing a physical, shared WSL/default switch, VPN, or unknown interface.'
    }
    # Hyper-V 外接交换机的宿主 vNIC 同样显示 Virtual=True；通过管理端口的 MAC 找到真实交换机类型。
    $hostPorts = @(Get-VMNetworkAdapter -ManagementOS | Where-Object { $_.MacAddress -eq ($nic.MacAddress -replace '[-:]','') })
    if ($hostPorts.Count -ne 1 -or !$hostPorts[0].SwitchId) { throw 'Dedicated host switch could not be established.' }
    $switch = Get-VMSwitch -Id $hostPorts[0].SwitchId
    if ($switch.SwitchType -ne 'Internal' -or $switch.Name -match 'WSL|Default Switch|VPN') {
        throw 'No confirmed dedicated internal Hyper-V switch.'
    }
    $assigned = @(Get-NetIPAddress -AddressFamily IPv4 -IPAddress $ApprovedAddress -AddressState Preferred)
    if ($assigned.Count -ne 1 -or $assigned[0].InterfaceIndex -ne $InterfaceIndex) { throw 'Address is not owned by the approved interface.' }
    $ipIf = Get-NetIPInterface -AddressFamily IPv4 -InterfaceIndex $InterfaceIndex
    if ($ipIf.Forwarding -ne 'Disabled' -or $ipIf.WeakHostReceive -ne 'Disabled' -or $ipIf.WeakHostSend -ne 'Disabled') {
        throw 'Interface does not have strong-host isolation.'
    }
    $listeners = @(Get-NetTCPConnection -State Listen -LocalPort $Port)
    if (@($listeners | Where-Object { $_.LocalAddress -notin @($ApprovedAddress,'127.0.0.1','::1') }).Count -or
        @($listeners | Where-Object { $_.LocalAddress -eq $ApprovedAddress -and (Get-Process -Id $_.OwningProcess).ProcessName -eq 'com.docker.backend' }).Count -ne 1) {
        throw 'No uniquely bound Docker Desktop listener, or this port is also exposed elsewhere.'
    }
    $published = @(Local-DockerFacts '{{json (index .NetworkSettings.Ports "9200/tcp")}}' $esName | ConvertFrom-Json)
    if (@($published | Where-Object { $_.HostIp -eq $ApprovedAddress -and $_.HostPort -eq "$Port" }).Count -ne 1 -or
        @($published | Where-Object { $_.HostIp -notin @($ApprovedAddress,'127.0.0.1','::1') }).Count) {
        throw 'The approved tuple is not an isolated publication of the local r01 ES container.'
    }
}

if ($mode -ne 'WindowsLoopback') {
    if ((Local-DockerFacts '{{.State.Running}} {{index .Config.Labels "com.docker.compose.project"}} {{index .Config.Labels "com.docker.compose.service"}}' $esName) -cne 'true bk-rag-dev-r01 elasticsearch') {
        throw 'Local r01 ES identity not confirmed.'
    }
}
if ($mode -eq 'WindowsLive') { Confirm-WindowsEndpoint }
if ($mode -eq 'ContainerControl' -and !$ContainerControl) { throw 'Container control was not selected.' }
foreach ($key in 'JAVA_TOOL_OPTIONS','_JAVA_OPTIONS','JDK_JAVA_OPTIONS','JDK_JAVAC_OPTIONS') {
    if ([Environment]::GetEnvironmentVariable($key)) { throw 'Refusing inherited JVM launcher options.' }
}
if (!(Test-Path -LiteralPath $jar -PathType Leaf)) { throw 'Package rag-service with JDK 17 first. This script does not build services.' }
$work = Join-Path $root ('.work\' + (Get-Date -Format 'yyyy-MM-dd') + '\host-es-' + [guid]::NewGuid().ToString('N'))
$classes = Join-Path $work 'probe'
$null = New-Item -ItemType Directory -Path $classes
try {
    # 只提取本项目的生产类与依赖，不执行 Boot 主类，也不加载根 .env。
    & "$env:SystemRoot\System32\tar.exe" -xf $jar -C $work 'BOOT-INF/classes/' 'BOOT-INF/lib/'
    if ($LASTEXITCODE -ne 0) { throw 'RAG package extraction failed.' }
    $cp = "$work\BOOT-INF\classes;$work\BOOT-INF\lib\*"
    & javac.exe --release 17 -proc:none -encoding UTF-8 -classpath $cp -d $classes $source
    if ($LASTEXITCODE -ne 0) { throw 'Probe compilation failed.' }
    if ($mode -eq 'ContainerControl') {
        # 使用已核对的本地容器 IP，而非 Windows 默认路由；不复用容器的环境或凭据。
        $rag = (Local-DockerFacts '{{.Id}} {{.Image}} {{.State.Running}} {{index .Config.Labels "com.docker.compose.project"}} {{index .Config.Labels "com.docker.compose.service"}}' $ragName) -split ' '
        if (($rag[2..4] -join ' ') -cne 'true bk-rag-dev-r01 rag-service') { throw 'Local r01 RAG identity not confirmed.' }
        $netFmt = '{{with (index .NetworkSettings.Networks "' + $network + '")}}{{.NetworkID}} {{.IPAddress}}{{end}}'
        $esNet = (Local-DockerFacts $netFmt $esName) -split ' '
        $ragNet = (Local-DockerFacts $netFmt $rag[0]) -split ' '
        if ($esNet[0] -notmatch '^[0-9a-f]{64}$' -or $ragNet[0] -ne $esNet[0]) { throw 'No confirmed shared r01 Docker network.' }
        Confirm-PrivateIPv4 $esNet[1]
        & docker --host $dockerEndpoint run --rm --pull=never --read-only --cap-drop=ALL --security-opt no-new-privileges `
            --network "container:$($rag[0])" --memory 384m --pids-limit 96 --tmpfs '/tmp:rw,noexec,nosuid,nodev,size=16m' `
            --mount "type=bind,source=$classes,target=/probe,readonly" --mount "type=bind,source=$template,target=/template.yaml,readonly" `
            --entrypoint java $rag[1] '-Xmx192m' '-XX:ActiveProcessorCount=2' '-Dloader.path=/probe' "-Dloader.main=$main" `
            -cp /app/rag-service-1.0.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher `
            ContainerControl $esNet[1] 9200 http /template.yaml
    } else {
        if ($mode -eq 'WindowsLive') { Confirm-WindowsEndpoint } else { $ApprovedAddress='127.0.0.1'; $Port=9200 }
        & java.exe '-Xmx192m' '-XX:ActiveProcessorCount=2' -cp "$classes;$cp" $main $mode $ApprovedAddress $Port $Scheme $template
    }
    if ($LASTEXITCODE -ne 0) { throw "ES verification failed ($mode)." }
} finally {
    Remove-Item -LiteralPath $work -Recurse -Force
}
