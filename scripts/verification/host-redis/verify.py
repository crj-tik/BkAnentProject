"""复验已开通的身份、Windows JVM 业务路径，以及运行中 Auth 的只读 token 边界。"""
from datetime import date
import http.client
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
acl = runpy.run_path(str(HERE / 'r01_acl.py'))
ROOT, require = acl['ROOT'], acl['require']


def auth_http():
    auth, = json.loads(acl['docker']('inspect', 'bk-rag-dev-r01-auth-service-1'))
    labels = auth['Config']['Labels']
    require(labels['com.docker.compose.project'] == 'bk-rag-dev-r01'
            and labels['com.docker.compose.service'] == 'auth-service'
            and Path(labels['com.docker.compose.project.working_dir']).resolve() == ROOT
            and auth['NetworkSettings']['Ports'].get('9101/tcp') == [{'HostIp': '127.0.0.1', 'HostPort': '9101'}],
            'refusing to send credentials to an unverified Auth endpoint')
    cfg = acl['envfile'](ROOT / '.secrets/rag-auth-r01/account.env')
    def request(method, path, *, body=None, token=None):
        conn = http.client.HTTPConnection('127.0.0.1', 9101, timeout=8)
        try:
            headers = {'Content-Type': 'application/json'}
            if token:
                headers['Authorization'] = 'Bearer ' + token
            conn.request(method, path, json.dumps(body) if body else None, headers)
            reply = conn.getresponse()
            return reply.status, json.loads(reply.read())
        finally:
            conn.close()

    status, login = request('POST', '/auth/login', body={'username': cfg['AUTH_ADMIN_USERNAME'],
                                                         'password': cfg['AUTH_ADMIN_PASSWORD']})
    require(status == 200 and login.get('success'), 'running Auth login failed')
    status, me = request('GET', '/auth/me', token=login['data']['accessToken'])
    require(status == 200 and me.get('success') and me['data']['username'] == cfg['AUTH_ADMIN_USERNAME'],
            'running Auth did not accept its own token')
    status, refused = request('GET', '/auth/me', token='r01-not-a-token')
    require(status == 401 and not refused.get('success') and refused['code'] == 'AUTH_UNAUTHORIZED',
            'running Auth did not reject invalid token')
    status, refused = request('GET', '/auth/me', token=login['data']['refreshToken'])
    require(status == 401 and not refused.get('success') and refused['code'] == 'AUTH_UNAUTHORIZED',
            'refresh token used as access token was not rejected')
    status, refused = request('POST', '/auth/refresh', body={'refreshToken': login['data']['accessToken']})
    require(status == 200 and not refused.get('success') and refused['code'] == 'AUTH_401',
            'access token used as refresh token was not rejected')
    print('Running Auth: own access accepted; malformed/wrong-type tokens denied; no logout/rotation of shared accounts.')


def probe():
    values = acl['run']()
    modules = ['agent-service', 'platform-operations-service', 'auth-service', 'common', 'common-a2a']
    classes = [ROOT / m / 'target/classes' for m in modules]
    jar, = (ROOT / 'agent-service/target').glob('agent-service-*.jar')
    require(all(p.is_dir() for p in classes), 'build the three services and upstream classes first')
    base = ROOT / '.work' / date.today().isoformat(); base.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=base, prefix='host-redis-') as work:
        work = Path(work); lib = work / 'lib'; lib.mkdir()
        # 只展开工程自己的 Boot JAR 中第三方运行依赖；当前模块及上游优先使用本机编译产物。
        with zipfile.ZipFile(jar) as z:
            for name in z.namelist():
                if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
                    with z.open(name) as src, (lib / Path(name).name).open('xb') as dest:
                        shutil.copyfileobj(src, dest)
        cp = os.pathsep.join(map(str, [work, *classes, lib / '*']))
        java = lambda cmd: str(Path(os.environ['JAVA_HOME']) / 'bin' / (cmd + '.exe')) if os.environ.get('JAVA_HOME') else cmd
        helper = ROOT / 'platform-operations-service/src/test/java/com/bkanent/common/a2a/VerifiedKnowledgeContext.java'
        subprocess.run([java('javac'), '-encoding', 'UTF-8', '--release', '17', '-cp', cp, '-d', work,
                        helper, HERE / 'HostRedisBusinessProbe.java'], check=True)
        credentials = acl['envfile'](ROOT / '.secrets/rag-auth-r01/redis.env')
        env = dict(os.environ, **values, AUTH_REDIS_USERNAME='auth-revocation',
                   AUTH_REDIS_PASSWORD=credentials['RAG_LOCAL_REDIS_PASSWORD'], R01_CA=str(acl['CA']))
        subprocess.run([java('java'), '-Dfile.encoding=UTF-8', '-cp', cp, 'HostRedisBusinessProbe'], env=env, check=True)
    auth_http()


if __name__ == '__main__':
    probe()
