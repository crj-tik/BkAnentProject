$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$parent = Join-Path $root '.secrets'
$dir = Join-Path $parent 'dev-infra-r01-minio'
$file = Join-Path $dir 'updates.env'
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User
$allowed = @($sid.Value, 'S-1-5-18', 'S-1-5-32-544')
function Assert-NotLink($path) {
    if ((Get-Item -Force -LiteralPath $path).Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Unexpected reparse point' }
}
function Assert-Acl($path) {
    Assert-NotLink $path
    $acl = Get-Acl -LiteralPath $path
    $rules = @($acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier]))
    $owners = @($rules | ForEach-Object { $_.IdentityReference.Value } | Sort-Object -Unique)
    if (($acl.GetOwner([Security.Principal.SecurityIdentifier])).Value -notin $allowed -or
        (Compare-Object ($allowed | Sort-Object -Unique) $owners) -or
        @($rules | Where-Object { $_.AccessControlType -ne 'Allow' }).Count) { throw 'Unexpected secret ACL' }
}
function New-Hex([int]$size) {
    $bytes = New-Object byte[] $size
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    return ([BitConverter]::ToString($bytes)).Replace('-', '').ToLowerInvariant()
}
Assert-NotLink $parent
if (-not (Test-Path -LiteralPath $dir)) {
    # 在目录创建时就关闭继承，避免写入凭据后才收紧权限。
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
$keys = @('MINIO_ACCESS_KEY', 'MINIO_SECRET_KEY')
$lines = [IO.File]::ReadAllLines((Join-Path $root '.env'))
$missing = @($keys | Where-Object {
    $assign = '^\s*(?:export\s+)?' + $_ + '\s*='
    $matchesForKey = @($lines -match $assign)
    if ($matchesForKey.Count -gt 1) { throw 'Duplicate application variable in root env' }
    $matchesForKey.Count -eq 0 -or $matchesForKey[0] -match ($assign + '\s*(?:""|\x27\x27)?\s*(?:#.*)?$')
})
if (Test-Path -LiteralPath $file) {
    Assert-Acl $file
    $present = @()
    foreach ($line in [IO.File]::ReadAllLines($file)) {
        if ($line -notmatch '^(MINIO_ACCESS_KEY|MINIO_SECRET_KEY)=([A-Za-z0-9_-]+)$' -or $Matches[1] -in $present) { throw 'Invalid staged variables; existing credentials were not changed' }
        $present += $Matches[1]
    }
    foreach ($key in $missing) { if ($key -notin $present) { throw 'Incomplete staging file; existing credentials were not changed' } }
} else {
    $staged = foreach ($key in $missing) {
        if ($key -eq 'MINIO_ACCESS_KEY') { "$key=bk-media-r01-$(New-Hex 8)" } else { "$key=$(New-Hex 32)" }
    }
    # CreateNew 排除并行覆盖；补值文件不复制根文件中已有的非空值。
    $stream = [IO.File]::Open($file, 'CreateNew', 'Write', 'None')
    try {
        $bytes = [Text.Encoding]::ASCII.GetBytes($(if ($staged) { ($staged -join "`n") + "`n" } else { '' }))
        $stream.Write($bytes, 0, $bytes.Length)
    } finally { $stream.Dispose() }
    Assert-Acl $file
}
Write-Output 'MinIO staging ready; directory and file ACL verified.'
