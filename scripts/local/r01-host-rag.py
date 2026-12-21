"""Windows r01 RAG 消费端调试入口；--verify 在检查后退出。不会调用外部模型。"""
import argparse
from datetime import datetime
import io
import json
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from urllib.error import URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
import zipfile


ROOT = Path(__file__).resolve().parents[2]
MAP = ROOT / '.secrets/host-jvm-r01/dubbo-map.properties'
TARGET = ROOT / 'rag-service/target/rag-service-1.0.0-SNAPSHOT.jar'
REGISTRY = 'nacos://127.0.0.1:8848?namespace=BK-AGENT&group=DEFAULT_GROUP&register=false'
# 只投影本进程需要的值，不读取或传入 root、Redis 管理员密码和真实模型 Key。
KEYS = '''NACOS_SERVER NACOS_SERVER_ADDR NACOS_NAMESPACE NACOS_CLIENT_USERNAME NACOS_CLIENT_PASSWORD
RAG_DUBBO_REGISTRY_ADDRESS RAG_HTTP_PORT RAG_DUBBO_PORT MYSQL_HOST MYSQL_PORT MYSQL_PARAMS MYSQL_DB_RAG
RAG_MYSQL_USER RAG_MYSQL_PASSWORD RAG_MILVUS_HOST RAG_MILVUS_PORT RAG_MILVUS_TOKEN RAG_MILVUS_SECURE
RAG_ELASTICSEARCH_URIS RAG_AUTH_RPC_SECRET AUTH_RAG_RPC_RESPONSE_KEY_ID AUTH_RAG_RPC_RESPONSE_SECRET
MEMORY_RAG_RPC_SECRET LISTING_RAG_RPC_SECRET AGENT_RAG_RPC_SECRET RAG_MEMORY_CANDIDATE_KEY_ID RAG_MEMORY_CANDIDATE_KEY_SECRET'''.split()
BASIC_ENV = {'PATH', 'PATHEXT', 'SYSTEMROOT', 'WINDIR', 'TEMP', 'TMP', 'SYSTEMDRIVE', 'HOMEDRIVE', 'HOMEPATH',
             'USERPROFILE', 'HOME', 'PROGRAMFILES', 'PROGRAMFILES(X86)', 'APPDATA', 'LOCALAPPDATA', 'PROGRAMDATA', 'JAVA_HOME'}


class Blocked(Exception):
    pass


def require(condition, reason):
    if not condition:
        raise Blocked(reason)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        raise Blocked('HTTP redirect refused')


HTTP = build_opener(ProxyHandler({}), NoRedirect())


def get_json(port, route):
    with HTTP.open(Request(f'http://127.0.0.1:{port}{route}'), timeout=3) as response:
        return json.load(response)


def environment():
    base = {k: v for k, v in os.environ.items() if k.upper() in BASIC_ENV}
    projection = {'services': {'host': {'image': 'scratch', 'environment': {k: '${' + k + ':-}' for k in KEYS}}}}
    output = subprocess.run(['docker', 'compose', '--project-directory', str(ROOT), '--env-file', str(ROOT/'.env'),
                             '-f', '-', 'config', '--format', 'json'], cwd=ROOT, env=base,
                            input=json.dumps(projection).encode(), capture_output=True, timeout=15)
    require(output.returncode == 0, 'Cannot resolve the local .env projection')
    selected = json.loads(output.stdout)['services']['host']['environment']
    require(set(selected) == set(KEYS), 'Unexpected environment keys')
    require(selected['NACOS_SERVER'] == selected['NACOS_SERVER_ADDR'] == '127.0.0.1:8848'
            and selected['NACOS_NAMESPACE'] == 'BK-AGENT', 'Unexpected Nacos target')
    require(selected['RAG_DUBBO_REGISTRY_ADDRESS'] == REGISTRY, 'Expected r01 consumer registry address')
    require(selected['RAG_MYSQL_USER'] == 'rag_runtime' and selected['MYSQL_DB_RAG'] == 'bk_rag'
            and selected['RAG_MYSQL_PASSWORD'], 'Expected scoped RAG datasource')
    require(selected['MYSQL_HOST'] == selected['RAG_MILVUS_HOST'] == '127.0.0.1', 'Unexpected DB/Milvus host')
    require(selected['RAG_HTTP_PORT'] == '19018' and selected['RAG_DUBBO_PORT'] == '21899', 'Unexpected host debug ports')
    return base, selected


def registry_members():
    def api(route, **params):
        query = urlencode(dict(namespaceId='BK-AGENT', groupName='DEFAULT_GROUP', **params))
        return get_json(8848, '/nacos/v1/ns/' + route + '?' + query)
    listing = api('service/list', pageNo=1, pageSize=500)
    names = listing.get('doms', [])
    require(listing.get('count') == len(names) and 'rag-service' in names, 'Incomplete registry inventory')
    return {s: sorted((h['ip'], h['port']) for h in api('instance/list', serviceName=s)['hosts'])
            for s in names if s in ('auth-service', 'rag-service', 'r01-windows-rag-debug')
            or s.startswith('providers:com.bkanent.common.rpc.')}


def is_listening(port):
    with socket.socket() as probe:
        probe.settimeout(0.3)
        return probe.connect_ex(('127.0.0.1', port)) == 0


def check_artifact():
    require(MAP.is_file() and MAP.resolve() == MAP, 'First provision the verified host Dubbo bridge')
    require(TARGET.is_file(), 'Package the current rag-service with its upstream dependencies')
    with zipfile.ZipFile(TARGET) as jar:
        require('BOOT-INF/classes/application-host-r01.yml' in jar.namelist()
                and 'BOOT-INF/classes/com/bkanent/rag/security/http/RagModelBudget.class' in jar.namelist(),
                'Rebuild the current RAG artifact')
        libs = [n for n in jar.namelist() if re.fullmatch(r'BOOT-INF/lib/common-[^/]+\.jar', n)]
        require(len(libs) == 1, 'Expected one packaged common artifact')
        with zipfile.ZipFile(io.BytesIO(jar.read(libs[0]))) as common:
            for spi in ('org.apache.dubbo.registry.AddressListener', 'org.apache.dubbo.remoting.Transporter'):
                require('META-INF/dubbo/' + spi in common.namelist(), 'Packaged artifact lacks host discovery adapter')


def launch(verify):
    require(os.name == 'nt' and Path.cwd().resolve() == ROOT, 'Run from the Windows workspace root')
    check_artifact()
    base, selected = environment()
    candidate = shutil.which('java', path=base.get('PATH'))
    require(candidate, 'Java 17 not on PATH')
    # Oracle javapath 是转发进程；必须持有实际 JVM 的句柄，--verify 退出才不会遗留监听者。
    props = subprocess.run([candidate, '-XshowSettings:properties', '-version'], env=base,
                           capture_output=True, timeout=12, check=True).stderr.decode(errors='replace')
    home = re.search(r'(?m)^\s*java\.home = (.+?)\s*$', props)
    require(home and re.search(r'(?m)^\s*java\.specification\.version = 17\s*$', props), 'Expected JDK 17')
    java = Path(home[1])/'bin/java.exe'
    require(java.is_file(), 'Could not locate the real Java 17 executable')
    require(not any(is_listening(port) for port in (19018, 21899)), 'Host debug ports already in use')
    before = registry_members()
    require(any(s.startswith('providers:') for s in before) and not before.get('r01-windows-rag-debug'),
            'No live providers or another host debugger is registered')
    runroot = ROOT/'runtime-logs/sessions'/datetime.now().strftime('%Y-%m-%d')/'r01-host-rag'
    runroot.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='debug-', dir=runroot, ignore_cleanup_errors=True) as tmp:
        env = dict(base, **selected)
        # Spring AI 构造器需要非空值。真实 Key 不传入；没有可用模型账本时，连诊断请求也不能出站。
        env.update(BK_HOST_DUBBO_ENABLED='true', BK_HOST_DUBBO_MAP=str(MAP), SPRING_PROFILES_ACTIVE='host-r01',
                   SILICONFLOW_API_KEY='host-debug-no-provider-credential', RAG_MODEL_BUDGET_FILE=str(Path(tmp)/'disabled-model-budget'),
                   RAG_INDEX_WORKER_ENABLED='false', RAG_VERSIONED_AUTHORIZATION_ENABLED='false')
        args = [java, '-Xms96m', '-Xmx448m', '-XX:ActiveProcessorCount=2', '-Dfile.encoding=UTF-8', '-Duser.home='+tmp,
                '-Ddubbo.application.migration.step=FORCE_INTERFACE', '-Ddubbo.registry.enable-empty-protection=false',
                '-Ddubbo.registry.register=false', '-Ddubbo.application.register-consumer=false', '-Ddubbo.provider.export=false',
                '-jar', str(TARGET), '--spring.config.import=nacos:rag-service.yaml?group=DEFAULT_GROUP',
                '--dubbo.application.name=r01-windows-rag-debug', '--dubbo.application.qos-enable=false',
                '--spring.cloud.nacos.discovery.enabled=false', '--spring.cloud.nacos.discovery.register-enabled=false',
                '--rag.index.worker.enabled=false', '--server.address=127.0.0.1', '--server.port=19018']
        # 框架启动日志可能展开私密环境；保留开发进程状态与安全错误，不将原始输出共享到终端。
        proc = subprocess.Popen(args, cwd=tmp, env=env, stdin=subprocess.DEVNULL,
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            deadline = time.monotonic() + 100
            alive = False
            while proc.poll() is None and time.monotonic() < deadline:
                try:
                    alive = get_json(19018, '/actuator/health/liveness')['status'] == 'UP'
                except (URLError, KeyError, TimeoutError, OSError):
                    pass
                if alive:
                    break
                time.sleep(0.5)
            require(alive, f'Host liveness failed, JVM exit={proc.poll()}; check Java 17, Nacos and the current artifact')
            require(registry_members() == before, 'Provider registry changed during host JVM startup')
            require(not is_listening(21899), 'Unexpected host provider listener')
            print('Host liveness UP at 127.0.0.1:19018; no provider registered or exported; external inference disabled.', flush=True)
            if not verify:
                proc.wait()
        finally:
            if proc.poll() is None:
                proc.terminate()
            try:
                proc.wait(15)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(10)
    if verify:
        require(not is_listening(19018) and not is_listening(21899), 'Host JVM still listening after exit')
        require(registry_members() == before, 'Provider registry changed after exit')
        print('Host verification finished; container registrations unchanged.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--verify', action='store_true')
    try:
        launch(parser.parse_args().verify)
    except (Blocked, OSError, ValueError, KeyError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        sys.exit(str(error) if isinstance(error, Blocked) else type(error).__name__)
