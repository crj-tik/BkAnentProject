"""Windows r01 专用：默认只验收；--apply 才补缺失身份，不提供任意命令入口。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import socket
import ssl
import subprocess
import tempfile
from contextlib import ExitStack

ROOT = Path(__file__).resolve().parents[3]
BOX = 'bk-rag-dev-r01-redis-1'
VAULT = ROOT / '.secrets/host-jvm-redis'
OUTPUT = VAULT / 'updates.env'
ACL = ROOT / '.secrets/dev-infra-r01-redis/acl/users.acl'
CA = ROOT / '.secrets/rag-auth-r01/tls/ca.crt'
OLD = {'default', 'rag-dev-app', 'auth-revocation', 'agent-authz-reader', 'authz-writer', 'authz-acl-admin'}
ENTRIES = ['supervisor.tasks', 'supervisor.tasks.async', 'supervisor.workflows', 'supervisor.workflows.async']
SCOPES = ['PERSONAL', 'STORE', 'REGION']
RATE = [f'{e}:{i}' for e in ENTRIES for i in ('user:*', 'session:*', 'anonymous')]
RANK = ['platform-operations:ranking:*:' + s for s in SCOPES]
ROLES = {
    'AGENT': ('agent-rate-limit', RATE, ['incr', 'pexpire']),
    'PLATFORM_OPERATIONS': ('platform-ranking', RANK, ['del', 'zadd', 'zrevrange', 'pexpire', 'select|1']),
}
# RESP3 握手和 Lettuce 客户端版本元数据；不授予通用 CLIENT、INFO 或 SELECT。
CONNECT = ['hello', 'client|setinfo']


def require(value, message):
    if not value:
        raise RuntimeError(message)


def envfile(path):
    return dict(line.split('=', 1) for line in path.read_text(encoding='utf-8-sig').splitlines()
                if line and not line.lstrip().startswith('#') and '=' in line)


def rules(prefix):
    _, patterns, commands = ROLES[prefix]
    return ['on', 'sanitize-payload', *('~' + p for p in patterns), 'resetchannels', '-@all',
            *('+' + c for c in CONNECT + commands)]


def rows(data):
    result = {}
    for line in data.decode('ascii').splitlines():
        word = line.split()
        require(len(word) >= 3 and word[0] == 'user' and word[1] not in result, 'unexpected ACL file format')
        result[word[1]] = word[2:]
    return result


def same_policy(row, prefix):
    # 只识别无 selector、先清空命令再逐项授权、且仅一个口令摘要的规范形式。
    grants = [s for s in row if not s.startswith('#')]
    return (sum(bool(re.fullmatch(r'#[0-9a-f]{64}', s)) for s in row) == 1
            and len(grants) == len(rules(prefix)) and set(grants) == set(rules(prefix))
            and all(grants.index('-@all') < i for i, s in enumerate(grants) if s.startswith('+')))


def docker(*args, input=None):
    p = subprocess.run(['docker', *args], input=input, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    require(p.returncode == 0, f'docker {args[0]} failed (exit {p.returncode})')
    return p.stdout.decode().strip()


def binding():
    state = json.loads(docker('inspect', BOX))[0]
    cmd = state['Config']['Cmd']
    mount = next(m for m in state['Mounts'] if m['Destination'] == '/run/r01-acl')
    labels = state['Config']['Labels']
    require(labels.get('com.docker.compose.project') == 'bk-rag-dev-r01'
            and labels.get('com.docker.compose.service') == 'redis'
            and Path(labels['com.docker.compose.project.working_dir']).resolve() == ROOT
            and set(state['NetworkSettings']['Networks']) == {'bk-rag-dev-r01_bk'}
            and any(m['Destination'] == '/data' and m.get('Name') == 'bk-rag-auth-r01_redis-data'
                    for m in state['Mounts'])
            and state['NetworkSettings']['Ports']['6380/tcp'] == [{'HostIp': '127.0.0.1', 'HostPort': '6380'}]
            and cmd[cmd.index('--aclfile') + 1] == '/run/r01-acl/users.acl'
            and cmd[cmd.index('--port') + 1] == '0' and mount['Type'] == 'bind'
            and mount['Source'].replace('\\', '/').lower().endswith(ACL.parent.as_posix()[2:].lower()),
            'not the approved r01 ACL bind mount / loopback TLS endpoint')
    check_mount(ACL.read_bytes())
    return state['Image'], state['State']['StartedAt']


def check_mount(data):
    digest = docker('exec', BOX, 'sha256sum', '/run/r01-acl/users.acl').split()[0]
    require(digest == hashlib.sha256(data).hexdigest(), 'host/container ACL file mismatch')


class Rejected(Exception):
    pass


class Wire:
    """仅用于固定的 TLS 管理断言；业务命令由 Windows JVM 的真实客户端执行。"""
    def __init__(self, stack, user, password):
        context = ssl.create_default_context(cafile=str(CA))
        tcp = stack.enter_context(socket.create_connection(('127.0.0.1', 6380), timeout=5))
        tls = stack.enter_context(context.wrap_socket(tcp, server_hostname='127.0.0.1'))
        self.stream = stack.enter_context(tls.makefile('rwb'))
        require(self.call('AUTH', user, password) == 'OK', 'Redis authentication failed')

    def call(self, *args):
        stream = self.stream
        stream.write(f'*{len(args)}\r\n'.encode())
        for item in args:
            data = item.encode()
            stream.write(f'${len(data)}\r\n'.encode() + data + b'\r\n')
        stream.flush()
        return self.read()

    def read(self):
        line = self.stream.readline()
        require(line.endswith(b'\r\n'), 'incomplete Redis response')
        kind, value = line[:1], line[1:-2].decode()
        if kind == b'-':
            raise Rejected(value)
        if kind == b'+':
            return value
        if kind == b'*':
            return [self.read() for _ in range(int(value))]
        if kind == b'$' and int(value) >= 0:
            data = self.stream.read(int(value))
            require(self.stream.read(2) == b'\r\n', 'invalid Redis string')
            return data.decode()
        raise RuntimeError('unexpected Redis management response')


def protect(apply):
    require(os.name == 'nt', 'requires Windows host and NTFS DACL')
    # 新目录在写入凭据前关闭继承。已有目录/文件只核对，不接管陌生权限或链接。
    script = r'''
$ErrorActionPreference='Stop'; $p=$env:R01_VAULT
$me=[Security.Principal.WindowsIdentity]::GetCurrent().User
$allowed=@($me.Value,'S-1-5-18','S-1-5-32-544')
if (!(Test-Path -LiteralPath $p)) {
  if ($env:R01_APPLY -ne '1') {throw 'no credential directory'}
  $acl=New-Object Security.AccessControl.DirectorySecurity
  $acl.SetAccessRuleProtection($true,$false); $acl.SetOwner($me)
  foreach ($s in $allowed) {
    $id=New-Object Security.Principal.SecurityIdentifier($s)
    $rule=New-Object Security.AccessControl.FileSystemAccessRule($id,'FullControl','ContainerInherit,ObjectInherit','None','Allow')
    $acl.AddAccessRule($rule)
  }
  [IO.Directory]::CreateDirectory($p,$acl) | Out-Null
}
foreach ($item in @($p, (Join-Path $p 'updates.env'))) {
  if (!(Test-Path -LiteralPath $item)) {continue}
  if ((Get-Item -Force -LiteralPath $item).Attributes -band [IO.FileAttributes]::ReparsePoint) {throw 'link refused'}
  $a=Get-Acl -LiteralPath $item
  if ($allowed -notcontains $a.GetOwner([Security.Principal.SecurityIdentifier]).Value) {throw 'unexpected owner'}
  if ($item -eq $p -and !$a.AreAccessRulesProtected) {throw 'inherited directory refused'}
  $rules=$a.GetAccessRules($true,$true,[Security.Principal.SecurityIdentifier]); $writer=$false
  foreach ($r in $rules) {
    if ($allowed -notcontains $r.IdentityReference.Value -or $r.AccessControlType -ne 'Allow') {throw 'unexpected ACE'}
    if ($r.IdentityReference.Value -eq $me.Value -and ($r.FileSystemRights -band 2)) {$writer=$true}
    if ($item -eq $p -and (($r.InheritanceFlags -band 3) -ne 3)) {throw 'unsafe inheritance'}
  }
  if (!$writer) {throw 'missing owner write access'}
}
'''
    # Windows PowerShell 5.1 必须加载自身的安全模块，避免继承 pwsh 7 的模块搜索路径。
    env = {k: v for k, v in os.environ.items() if k.upper() != 'PSMODULEPATH'}
    p = subprocess.run(['powershell.exe', '-NoProfile', '-NonInteractive', '-Command', script],
                       env={**env, 'R01_VAULT': str(VAULT), 'R01_APPLY': str(int(apply))}, capture_output=True)
    require(p.returncode == 0, 'credential vault missing or DACL not restricted to owner/SYSTEM/Administrators')


def dry(admin, user, allowed, *cmd):
    result = admin.call('ACL', 'DRYRUN', user, *cmd)
    # Redis 7.4 DRYRUN 拒绝给出文本回复；实际执行才返回 NOPERM。认证/语法错误不是拒绝证据。
    expected = result == 'OK' if allowed else result.startswith(f'User {user} has no permissions to ')
    require(expected, f'unexpected ACL result: {user} {cmd[0]}')


def matrix(admin, prefix, user):
    agent = prefix == 'AGENT'
    key = 'supervisor.tasks:user:r01-check' if agent else 'platform-operations:ranking:r01-check:PERSONAL'
    for pattern in (RATE if agent else RANK):
        k = pattern.replace('*', 'r01-check')
        for cmd in ([('INCR', k)] if agent else [('DEL', k), ('ZADD', k, '1', 'fixture'),
                                                   ('ZREVRANGE', k, '0', '0', 'WITHSCORES')]) + [('PEXPIRE', k, '1000')]:
            dry(admin, user, True, *cmd)
    for k in ('auth:token:revoked:r01-check', 'authz:r01-check:head', 'rag:dev:r01-check',
              'supervisor.tasks:other', 'supervisor.other:user:r01-check', 'platform-operations:ranking:r01-check:OTHER',
              'platform-operations:ranking:r01-check:STORE' if agent else 'supervisor.workflows:anonymous'):
        dry(admin, user, False, 'PEXPIRE', k, '1')
    for cmd in [('GET', key), ('SET', key, '1'), ('EXPIRE', key, '1'), ('PTTL', key), ('KEYS', '*'),
                ('SCAN', '0'), ('FLUSHDB',), ('EVAL', 'return 1', '0'), ('PUBLISH', 'authz:versions', '1'),
                ('ACL', 'USERS'), ('CONFIG', 'GET', 'port'), ('INCRBY', key, '1'), ('SELECT', '2'),
                (('DEL', key) if agent else ('INCR', key))]:
        dry(admin, user, False, *cmd)
    dry(admin, user, not agent, 'SELECT', '1')


def credentials(prefix, disk, live, source, mine, apply):
    canonical = ROLES[prefix][0]
    uk, pk = prefix + '_REDIS_USERNAME', prefix + '_REDIS_PASSWORD'
    matches = [u for u, row in disk.items() if same_policy(row, prefix) and u not in OLD]
    require(len(matches) <= 1, f'ambiguous {prefix} identities')
    user = next(iter(matches), canonical)
    require(user not in OLD and (user not in disk or user in matches) and (user not in live or user in disk),
            f'{prefix}: existing identity not proven to match purpose; no reset')
    candidates = [f for f in (mine, source) if f.get(uk) or f.get(pk)]
    require(all(f.get(uk) == user and f.get(pk) for f in candidates), f'{prefix}: conflicting credential source')
    passwords = {f[pk] for f in candidates}
    require(len(passwords) <= 1, f'{prefix}: password sources disagree')
    if user in disk:
        require(passwords, f'{prefix}: supply existing matching credential, never rotate it here')
    require(passwords or apply, f'{prefix} credentials missing; verify-only did not provision')
    password = next(iter(passwords), None) or secrets.token_hex(32)
    digest = '#' + hashlib.sha256(password.encode()).hexdigest()
    if user in disk:
        require(digest in disk[user], f'{prefix}: credential does not match persisted identity')
    return user, password, digest


def persist_output(values, apply):
    if OUTPUT.exists():
        require(envfile(OUTPUT) == values, 'existing updates.env is not the exact four matching entries')
    else:
        require(apply, 'missing handoff file')
        with tempfile.NamedTemporaryFile(dir=VAULT, delete=False) as tmp:
            name = Path(tmp.name)
            tmp.write(''.join(f'{k}={v}\n' for k, v in values.items()).encode())
            tmp.flush(); os.fsync(tmp.fileno())
        try:
            os.rename(name, OUTPUT)  # Windows 不覆盖已存在目标。
        finally:
            name.unlink(missing_ok=True)
    protect(False)


def cold_load(image, source, ids):
    # 使用同一不可变镜像和只读 ACL 文件；不挂 TLS 私钥或共享 /data，也不发布端口。
    shell = '''set -eu
read -r REDISCLI_AUTH; export REDISCLI_AUTH
redis-server --aclfile /proof/users.acl --port 0 --unixsocket /tmp/r --save '' --appendonly no >/dev/null 2>&1 &
pid=$!
for i in 1 2 3 4 5 6 7 8 9 10; do [ ! -S /tmp/r ] || break; sleep .2; done
kill -0 "$pid"
r() { redis-cli -e --raw -s /tmp/r --user authz-acl-admin "$@"; }
[ "$(r ACL WHOAMI)" = authz-acl-admin ]
[ "$(r ACL DRYRUN "$1" INCR supervisor.tasks:anonymous)" = OK ]
[ "$(r ACL DRYRUN "$2" ZREVRANGE platform-operations:ranking:fixture:STORE 0 1 WITHSCORES)" = OK ]
'''
    docker('run', '--rm', '--pull=never', '--network', 'none', '--read-only', '--cap-drop=ALL', '--user', 'redis',
           '--tmpfs', '/tmp', '--tmpfs', '/data', '--mount', f'type=bind,source={ACL.parent},target=/proof,readonly',
           '-i', '--entrypoint', 'sh', image, '-c', shell, 'sh', ids['AGENT'][0], ids['PLATFORM_OPERATIONS'][0],
           input=(source['REDIS_ADMIN_PASSWORD'] + '\n').encode())
    print('Existing ACL bytes preserved; exact mounted file passed isolated cold load, shared Redis not restarted.')


def run(apply=False):
    source = envfile(ROOT / '.env')
    require((source['REDIS_HOST'], source['REDIS_PORT'], source['REDIS_TLS'], source['REDIS_ADMIN_USER']) ==
            ('127.0.0.1', '6380', 'true', 'authz-acl-admin') and (ROOT / source['REDIS_TLS_CA_CERT']).resolve() == CA,
            'refusing a target other than r01 loopback TLS')
    image, start = binding()
    protect(apply)
    before = ACL.read_bytes(); disk = rows(before)
    with ExitStack() as stack:
        admin = Wire(stack, source['REDIS_ADMIN_USER'], source['REDIS_ADMIN_PASSWORD'])
        require(admin.call('ACL', 'WHOAMI') == source['REDIS_ADMIN_USER'], 'wrong admin identity')
        live = set(admin.call('ACL', 'USERS')); mine = envfile(OUTPUT) if OUTPUT.exists() else {}
        require(OLD <= live and live <= disk.keys() and OLD <= disk.keys(), 'live/persisted r01 users inconsistent')
        ids = {p: credentials(p, disk, live, source, mine, apply) for p in ROLES}
        require(set(disk) - live <= {u for u, _, _ in ids.values()}, 'unrelated pending ACL change; stop')
        values = {f'{p}_REDIS_{k}': v for p, (u, w, _) in ids.items() for k, v in [('USERNAME', u), ('PASSWORD', w)]}
        require(len({w for _, w, _ in ids.values()}) == len(ids), 'distinct credentials required')
        for p, (u, w, _) in ids.items():
            if u in live:
                Wire(stack, u, w); matrix(admin, p, u)
            else:
                require(apply, f'{u} missing at runtime')
        persist_output(values, apply)
        # 不执行全局 ACL SAVE/LOAD：只在已确认的启动文件末尾追加缺行，完整保留旧字节。
        extra = ''.join(' '.join(['user', u, *rules(p), h]) + '\n' for p, (u, _, h) in ids.items() if u not in disk).encode()
        if extra:
            require(before.endswith(b'\n') and ACL.read_bytes() == before, 'ACL file changed; stop')
            with ACL.open('ab') as f:
                f.write(extra); f.flush(); os.fsync(f.fileno())
        check_mount(before + extra)
        for p, (u, w, h) in ids.items():
            if u not in live:
                require(u not in admin.call('ACL', 'USERS'), 'concurrent provisioning; stop')
                # 新用户初始无权，绝不以 reset 或新密码接管已存在的身份。
                require(admin.call('ACL', 'SETUSER', u, *rules(p), h) == 'OK', 'create failed')
            Wire(stack, u, w); matrix(admin, p, u)
            print(f'{p}: {u} {"reused" if u in live else "created"}; command/key/DB matrix passed')
        for user in OLD:
            for cmd in [('INCR', 'supervisor.tasks:user:r01-check'), ('ZADD', 'platform-operations:ranking:r01-check:STORE', '1', 'x')]:
                dry(admin, user, False, *cmd)
        token = 'auth:token:revoked:r01-check'
        for user in OLD | {u for u, _, _ in ids.values()}:
            dry(admin, user, user == 'auth-revocation', 'SET', token, '1', 'EX', '5')
            dry(admin, user, user == 'auth-revocation', 'EXISTS', token)
        head = 'authz:r01-check:head'
        dry(admin, 'agent-authz-reader', True, 'GET', head)
        dry(admin, 'agent-authz-reader', False, 'SET', head, '1')
        dry(admin, 'authz-writer', True, 'SET', head, '1')
        dry(admin, 'rag-dev-app', True, 'SET', 'rag:dev:r01-check', '1')
        dry(admin, 'rag-dev-app', False, 'GET', head)
        require(set(admin.call('ACL', 'USERS')) == set(rows(before + extra)), 'unexpected runtime users')
    cold_load(image, source, ids)
    require(ACL.read_bytes() == before + extra and binding() == (image, start), 'ACL drift or shared Redis restarted')
    return values


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    run(parser.parse_args().apply)
