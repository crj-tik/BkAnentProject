"""按当前 r01 容器与 Nacos 双重核对的身份生成宿主地址映射；不改业务容器。"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import urllib.parse
import urllib.request

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
MAP = ROOT / '.secrets/host-jvm-r01/dubbo-map.properties'
PROJECT = 'bk-rag-dev-r01'
NETWORK = PROJECT + '_bk'
FORWARDS = ('auth-forward', 'rag-forward')
SERVICES = {
    'auth-service': (PROJECT, 20881, 21881,
                     ('AuthPermissionRpcService', 'A2aBeaconRpcService', 'RagPrincipalRpcService')),
    'rag-service': (PROJECT, 20898, 21898,
                    ('RagIndexRpcService', 'RagSpaceAdminRpcService', 'RagRetrievalRpcService', 'MemoryRagRetrievalRpcService')),
}


def docker(*args, env=None):
    return subprocess.check_output(['docker', *args], text=True, env=env, timeout=90).strip()


def compose(*args, ids=None):
    return docker('compose', '--project-directory', str(ROOT), '--env-file', str(ROOT / '.env'),
                  '-p', PROJECT, '-f', str(ROOT / 'docker-compose.r01.yml'), '--profile', 'host-dubbo', *args,
                  env={**os.environ, 'COMPOSE_REMOVE_ORPHANS': 'false', **(ids or {})})


def field(container, template):
    return docker('inspect', '--format', template, container)


def check_owner(cid, service):
    labels = json.loads(field(cid, '{{json .Config.Labels}}'))
    if (labels['com.docker.compose.project'] != PROJECT or labels['com.docker.compose.service'] != service
            or Path(labels['com.docker.compose.project.working_dir']).resolve() != ROOT
            or set(json.loads(field(cid, '{{json .NetworkSettings.Networks}}'))) != {NETWORK}):
        raise ValueError('unexpected r01 identity: ' + service)


def registry(service):
    query = urllib.parse.urlencode(dict(namespaceId='BK-AGENT', groupName='DEFAULT_GROUP',
                                        serviceName=f'providers:{service}::', healthyOnly='true'))
    url = 'http://127.0.0.1:8848/nacos/v1/ns/instance/list?' + query
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(url, timeout=5) as res:
        return json.load(res)['hosts']


def identities():
    ids, lines = {}, []
    for app, (project, rpc, published, interfaces) in SERVICES.items():
        container = docker('ps', '-q', '--no-trunc', '--filter', f'label=com.docker.compose.project={project}',
                           '--filter', f'label=com.docker.compose.service={app}')
        if not re.fullmatch('[a-f0-9]{64}', container):
            raise ValueError('missing or ambiguous Compose provider: ' + app)
        check_owner(container, app)
        ip = field(container, '{{(index .NetworkSettings.Networks "' + NETWORK + '").IPAddress}}')
        ids[app.split('-')[0].upper() + '_TARGET_ID'] = container[:12]
        lines.append(f'{app}={ip}')
        for interface in interfaces:
            service = 'com.bkanent.common.rpc.' + interface
            matches = [item['metadata'] for item in registry(service)
                       if item['healthy'] and item['enabled'] and item['ip'] == ip and item['port'] == rpc
                       and all(item['metadata'].get(k) == v for k, v in dict(application=app, interface=service,
                               path=service, protocol='dubbo', side='provider', category='providers').items())]
            if len(matches) != 1 or not re.fullmatch(r'\d+', matches[0].get('timestamp', '')):
                raise ValueError('missing or ambiguous live Dubbo identity: ' + interface)
            lines.append(f'{app}.{service}={matches[0]["timestamp"]}')
        print(f'{app} {ip}:{rpc} -> 127.0.0.1:{published} ({len(interfaces)} typed interfaces)')
    return ids, lines


def verify_ports():
    for app, (_, rpc, published, _) in SERVICES.items():
        forward = app.split('-')[0] + '-forward'
        cid = compose('ps', '-q', forward)
        check_owner(cid, forward)
        if field(cid, '{{.State.Health.Status}}') != 'healthy':
            raise ValueError('unhealthy forward: ' + forward)
        ports = json.loads(field(cid, '{{json .NetworkSettings.Ports}}'))
        if ports != {f'{rpc}/tcp': [{'HostIp': '127.0.0.1', 'HostPort': str(published)}]}:
            raise ValueError('unexpected published ports: ' + forward)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['up', 'check', 'down'])
    action = parser.parse_args().action
    for forward in FORWARDS:
        existing = compose('ps', '-aq', forward)
        if existing:
            check_owner(existing, forward)
    if action == 'down':
        # 转发器与数据服务同属一个项目，绝不能在此执行整个项目的 down。
        compose('rm', '-s', '-f', *FORWARDS)
        MAP.unlink(missing_ok=True)
        return
    ids, lines = identities()
    expected = '\n'.join(lines) + '\n'
    if action == 'up':
        compose('up', '-d', '--no-deps', '--no-build', '--pull', 'never', '--wait', '--wait-timeout', '45',
                *FORWARDS, ids=ids)
    verify_ports()
    for key, target in ids.items():
        cid = compose('ps', '-q', key.split('_')[0].lower() + '-forward')
        if 'TARGET_ID=' + target not in json.loads(field(cid, '{{json .Config.Env}}')):
            raise ValueError('stale forwarding target; rerun up')
    if action == 'check':
        if MAP.read_text(encoding='ascii') != expected:
            raise ValueError('stale identity map; rerun up')
    else:
        MAP.parent.mkdir(exist_ok=True, parents=True)
        with tempfile.NamedTemporaryFile(mode='w', dir=MAP.parent, delete=False, encoding='ascii') as tmp:
            tmp.write(expected)
        os.replace(tmp.name, MAP)
    print('BK_HOST_DUBBO_MAP=' + str(MAP))


if __name__ == '__main__':
    main()
