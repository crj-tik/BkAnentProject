"""使用已打包 RAG/Agent 的真实 classpath 分别从 Windows 和原 bk 网络发 typed RPC。"""
import argparse
from datetime import date
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import urllib.request
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
MAP = ROOT / '.secrets/host-jvm-r01/dubbo-map.properties'
SIGNING = ('LISTING_RAG_RPC_SECRET', 'AUTH_RAG_RPC_RESPONSE_KEY_ID', 'AUTH_RAG_RPC_RESPONSE_SECRET')
JDK = 'eclipse-temurin@sha256:163b4478e9f04b27dfa6e0c598fe27727b7bf79b75acd2638cff9d264c258735'


def fields(path, names):
    values = {}
    for line in path.read_text(encoding='utf-8-sig').splitlines():
        key, sep, value = line.partition('=')
        if sep and key in names:
            if key in values:
                raise ValueError('duplicate field: ' + key)
            values[key] = value.removesuffix('\r')
    if set(values) != set(names) or not all(values.values()):
        raise ValueError('required account or signing fields missing')
    return values


def login():
    account = fields(ROOT / '.secrets/rag-auth-r01/account.env', ('AUTH_ADMIN_USERNAME', 'AUTH_ADMIN_PASSWORD'))
    req = urllib.request.Request('http://127.0.0.1:9101/auth/login', headers={'Content-Type': 'application/json'},
            data=json.dumps(dict(username=account['AUTH_ADMIN_USERNAME'], password=account['AUTH_ADMIN_PASSWORD'])).encode())
    # 身份只交给本机既有 Auth，不跟随重定向到第三方。
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *args):
            return None
    with urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect()).open(req, timeout=10) as response:
        result = json.load(response)
    if result.get('success') is not True or result['data'].get('roleCode') != 'ADMIN':
        raise ValueError('dedicated ADMIN login rejected')
    return {'PROBE_TOKEN': result['data']['accessToken'], 'PROBE_ACTOR': str(result['data']['userId'])}


def unpack(jar, tmp):
    lib = tmp / 'lib'
    lib.mkdir()
    found = False
    with zipfile.ZipFile(jar) as runtime:
        for name in runtime.namelist():
            if not name.startswith('BOOT-INF/lib/') or not name.endswith('.jar'):
                continue
            target = lib / Path(name).name
            with runtime.open(name) as src, target.open('xb') as out:
                shutil.copyfileobj(src, out)
            if target.name.startswith('common-1.'):
                with zipfile.ZipFile(target) as common:
                    spi = 'META-INF/dubbo/org.apache.dubbo.registry.AddressListener'
                    transport = 'META-INF/dubbo/org.apache.dubbo.remoting.Transporter'
                    found = (spi in common.namelist() and b'HostLoopbackAddressListener' in common.read(spi)
                             and transport in common.namelist() and b'HostLoopbackTransporter' in common.read(transport))
    if not found:
        raise ValueError('consumer SPI absent in packaged common; rebuild application jar with -am')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, default=ROOT / 'rag-service/target/rag-service-1.0.0-SNAPSHOT.jar')
    parser.add_argument('--mode', choices=('host', 'container', 'both'), default='both')
    args = parser.parse_args()
    subprocess.run([sys.executable, '-I', str(HERE / 'bridge.py'), 'check'], check=True)
    tmpbase = ROOT / '.work' / date.today().isoformat()
    tmpbase.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='host-dubbo-', dir=tmpbase) as work:
        tmp = Path(work)
        unpack(args.jar.resolve(), tmp)
        classes = tmp / 'classes'
        classes.mkdir()
        subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-cp', str(tmp / 'lib/*'), '-d', str(classes),
                        str(HERE / 'HostDiscoveryProbe.java')], check=True, timeout=60)
        # 防止继承 shell 中的其他环境、账号、静态 provider 覆盖或 JVM 调试选项。
        env = {k: v for k, v in os.environ.items() if k.upper() in {'PATH', 'SYSTEMROOT', 'WINDIR', 'TMP', 'TEMP',
               'USERPROFILE', 'HOME', 'LOCALAPPDATA', 'APPDATA', 'COMSPEC', 'PATHEXT', 'JAVA_HOME', 'DOCKER_CONFIG'}}
        secrets = {**fields(ROOT / '.env', SIGNING), **login()}
        opts = ['-Xmx384m', '-Ddubbo.application.migration.step=FORCE_INTERFACE', '-Ddubbo.application.qos-enable=false',
                '-Ddubbo.consumer.retries=0', '-Dnacos.logging.default.config.enabled=false']
        mainclass = 'com.bkanent.verification.HostDiscoveryProbe'
        registry = 'nacos://{}:8848?namespace=BK-AGENT&group=DEFAULT_GROUP&register=false'
        if args.mode in ('host', 'both'):
            print('--- Windows JVM / packaged consumer adapter ---', flush=True)
            host = {**env, **secrets, 'BK_HOST_DUBBO_ENABLED': 'true', 'BK_HOST_DUBBO_MAP': str(MAP),
                    'PROBE_REGISTRY': registry.format('127.0.0.1')}
            subprocess.run(['java', *opts, '-Duser.home=' + work, '-cp', str(classes) + os.pathsep + str(tmp / 'lib/*'),
                            mainclass], env=host, cwd=tmp, check=True, timeout=100)
        if args.mode in ('container', 'both'):
            print('--- bk container / same package, adapter disabled ---', flush=True)
            # 通过 stdin 传给临时进程，不将 token 或 HMAC 写到容器配置、参数或文件中。
            params = {**secrets, 'PROBE_REGISTRY': registry.format('nacos')}
            if any('\n' in v or '\r' in v for v in params.values()):
                raise ValueError('multiline values are not supported')
            cmd = ['docker', 'run', '--rm', '-i', '--pull', 'never', '--network', 'bk-rag-dev-r01_bk', '--read-only',
                   '--user', '65534:65534', '--cap-drop=ALL', '--security-opt', 'no-new-privileges', '--pids-limit', '192',
                   '--memory', '640m', '--tmpfs', '/tmp:rw,nosuid,nodev,size=64m', '--workdir', '/tmp',
                   '--mount', f'type=bind,source={tmp},target=/input,readonly', '--entrypoint', 'sh', JDK, '-eu', '-c',
                   'while IFS= read -r line; do export "$line"; done; exec "$@"', 'sh', 'java', *opts,
                   '-Duser.home=/tmp', '-cp', '/input/classes:/input/lib/*', mainclass]
            subprocess.run(cmd, input=''.join(f'{k}={v}\n' for k, v in params.items()).encode('utf-8'), env=env,
                           check=True, timeout=120)


if __name__ == '__main__':
    main()
