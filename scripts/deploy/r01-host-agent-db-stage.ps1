param([Parameter(Mandatory=$true)][ValidateSet('new','existing')][string]$Account)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$parent = Join-Path $root '.secrets'
$dir = Join-Path $parent 'host-jvm-agent-db'
$file = Join-Path $dir 'updates.env'
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User
$allowed = @($sid.Value, 'S-1-5-18', 'S-1-5-32-544') | Sort-Object -Unique
function Assert-NotLink($path) {
    if ((Get-Item -Force -LiteralPath $path).Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Unexpected reparse point' }
}
function Assert-Acl($path) {
    Assert-NotLink $path
    $acl = Get-Acl -LiteralPath $path
    $rules = @($acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier]))
    if ($acl.GetOwner([Security.Principal.SecurityIdentifier]).Value -notin $allowed -or !$rules.Count -or
        @($rules | Where-Object { $_.IdentityReference.Value -notin $allowed -or $_.AccessControlType -ne 'Allow' }).Count) {
        throw 'Unexpected secret ACL'
    }
}
Assert-NotLink $parent
if (!(Test-Path -LiteralPath $dir)) {
    # 写文件前限制继承；只准当前用户、SYSTEM 和本机管理员。
    $acl = New-Object Security.AccessControl.DirectorySecurity
    $acl.SetAccessRuleProtection($true, $false)
    $acl.SetOwner($sid)
    foreach ($id in $allowed) {
        $who = New-Object Security.Principal.SecurityIdentifier $id
        $acl.AddAccessRule((New-Object Security.AccessControl.FileSystemAccessRule($who, 'FullControl', 'ContainerInherit,ObjectInherit', 'None', 'Allow')))
    }
    [void][IO.Directory]::CreateDirectory($dir, $acl)
}
Assert-Acl $dir
$keys = @('DEV_APP_MYSQL_USER','DEV_APP_MYSQL_PASSWORD')
$values = @{}
foreach ($line in [IO.File]::ReadAllLines((Join-Path $root '.env'))) {
    if ($line -match '^\s*(?:export\s+)?(DEV_APP_MYSQL_USER|DEV_APP_MYSQL_PASSWORD)\s*=\s*(.*?)\s*$') {
        if ($values.ContainsKey($Matches[1])) { throw 'Duplicate root variable' }
        $values[$Matches[1]] = $Matches[2]
    }
}
function Assert-Pair($lines) {
    if ($lines.Count -ne 2 -or $lines[0] -cne 'DEV_APP_MYSQL_USER=agent_host_jvm' -or
        $lines[1] -cnotmatch '^DEV_APP_MYSQL_PASSWORD=[a-f0-9]{64}$') { throw 'Invalid Agent credential pair' }
}
$hasRoot = $values[$keys[0]] -or $values[$keys[1]]
$pair = @($keys | ForEach-Object { "$_=$($values[$_])" })
if ($hasRoot) { Assert-Pair $pair }
if (Test-Path -LiteralPath $file) {
    Assert-Acl $file
    $staged = [IO.File]::ReadAllLines($file)
    Assert-Pair $staged
    if ($hasRoot -and ($pair -join "`n") -cne ($staged -join "`n")) { throw 'Staged and root credentials differ' }
} else {
    # 已有账号但没有已知凭据时，不猜密码也不接管。
    if (!$hasRoot) {
        if ($Account -ne 'new') { throw 'Existing account requires its original credentials' }
        $bytes = New-Object byte[] 32
        $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        $pair = @('DEV_APP_MYSQL_USER=agent_host_jvm', ('DEV_APP_MYSQL_PASSWORD=' + [BitConverter]::ToString($bytes).Replace('-', '').ToLowerInvariant()))
    }
    $stream = [IO.File]::Open($file, 'CreateNew', 'Write', 'None')
    try {
        $bytes = [Text.Encoding]::ASCII.GetBytes(($pair -join "`n") + "`n")
        $stream.Write($bytes, 0, $bytes.Length)
    } finally { $stream.Dispose() }
    Assert-Acl $file
}
Write-Output 'Staged pair and Windows ACL verified; root dotenv unchanged.'
