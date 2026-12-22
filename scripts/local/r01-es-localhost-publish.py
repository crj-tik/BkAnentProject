"""在 Windows 的指定本机 IP 上发布 r01 ES。必须先安装并核实仅本机来源的防火墙规则。"""
import argparse
from collections import Counter
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[2]
PROJECT = 'bk-rag-dev-r01'
PIPE = 'npipe:////./pipe/dockerDesktopLinuxEngine'
BASE = 'docker-compose.rag-dev.yml'
OVERLAY = 'docker/dev-infra/r01-es-localhost.yml'
NAME = PROJECT + '-elasticsearch-1'
VOLUME = PROJECT + '_elasticsearch-data'
NETWORK = PROJECT + '_bk'
IMAGE = 'docker.elastic.co/elasticsearch/elasticsearch:8.15.3@sha256:01c1732062b4a846c5ca687b0094b89bad0bfed00c6d71626db32fb8f3131a78'
LABEL = 'local.bk.r01-es-self-only'
LOOP = '127.0.0.1'
PORT = 9200
PRIVATE = [ipaddress.IPv4Network(x) for x in ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')]


class Stop(Exception):
    pass


def require(ok, why):
    if not ok:
        raise Stop(why)


def canonical(address):
    ip = ipaddress.IPv4Address(address)
    require(str(ip) == address and any(ip in n for n in PRIVATE), 'Expected an explicit RFC1918 Wi-Fi IPv4 address')
    return address


def command(args, address=None, timeout=30):
    keep = {'PATH','PATHEXT','SYSTEMROOT','WINDIR','PROGRAMFILES','PROGRAMFILES(X86)','PROGRAMDATA',
            'APPDATA','LOCALAPPDATA','USERPROFILE','HOME','TEMP','TMP','SYSTEMDRIVE','COMSPEC','OS',
            'PROCESSOR_ARCHITECTURE','PROCESSOR_IDENTIFIER','PSMODULEPATH'}
    env = {k: v for k, v in os.environ.items() if k.upper() in keep}
    if address:
        env['R01_ES_LOCAL_ADDRESS'] = address
    return subprocess.run(args, cwd=ROOT, env=env, capture_output=True, timeout=timeout)


def docker(*args, address=None, timeout=30):
    proc = command(['docker', '--host', PIPE, *args], address, timeout)
    require(proc.returncode == 0, 'Local Docker command failed: ' + ' '.join(args[:2]))
    return proc.stdout.decode('utf-8')


def compose(address, use_overlay, *args, timeout=30):
    files = ['-f', BASE] + (['-f', OVERLAY] if use_overlay else [])
    return docker('compose', '--project-directory', str(ROOT), '--env-file', str(ROOT/'.env'), '-p', PROJECT,
                  *files, *args, address=address, timeout=timeout)


def guard(address):
    res = command(['powershell.exe','-NoProfile','-NonInteractive','-File',str(ROOT/'scripts/local/r01-es-localhost-firewall.ps1'),
                   '-Action','Check','-Address',address], timeout=90)
    try:
        data = json.loads(res.stdout.decode('utf-8-sig'))
    except (UnicodeError, ValueError):
        raise Stop('Cannot verify effective firewall rules; no publication permitted') from None
    reason = data.get('reason', '')
    if not re.fullmatch(r'[A-Za-z0-9_ .:-]{1,120}', reason):
        reason = 'Firewall rules could not be verified'
    require(res.returncode == 0 and data.get('ready') is True and data.get('address') == address
            and data.get('port') == PORT, reason)


def exact_bindings(items, address, active):
    expected = [(LOOP, PORT, PORT, 'tcp')] + ([(address, PORT, PORT, 'tcp')] if active else [])
    require(Counter(items) == Counter(expected), 'Unexpected port binding; refusing to touch container')


def container(address, healthy=True):
    data, = json.loads(docker('inspect','--type','container',NAME))
    tags = data['Config']['Labels']
    require(tags.get('com.docker.compose.project') == PROJECT and tags.get('com.docker.compose.service') == 'elasticsearch'
            and Path(tags.get('com.docker.compose.project.working_dir', '')).resolve() == ROOT, 'Wrong r01 worktree/container')
    require(data['Config']['Image'] == IMAGE and set(data['NetworkSettings']['Networks']) == {NETWORK}, 'Wrong image/network')
    mounts = data['Mounts']
    require(len(mounts) == 1 and mounts[0].get('Name') == VOLUME and mounts[0]['Destination']=='/usr/share/elasticsearch/data', 'Wrong ES volume')
    active = tags.get(LABEL) == 'v1'
    require(active or LABEL not in tags, 'Unrecognized publication owner')
    tables = [data['HostConfig']['PortBindings']]
    if healthy:
        tables.append(data['NetworkSettings']['Ports'])
    for bindings in tables:
        exact_bindings([(b['HostIp'], int(b['HostPort']), int(k.split('/')[0]), k.split('/')[1])
                        for k, values in (bindings or {}).items() for b in (values or [])], address, active)
    if healthy:
        require(data['State'].get('Health', {}).get('Status')=='healthy', 'Start the original ES and confirm health first')
    return data['Id'], active


def render(address, active):
    model = json.loads(compose(address, active,'config','--no-env-resolution','--format','json','elasticsearch'))
    svc = model['services']['elasticsearch']
    require(model['name']==PROJECT and svc['image']==IMAGE and set(svc['networks'])=={'bk'}
            and model['volumes']['elasticsearch-data']['name']==VOLUME,'Wrong rendered deployment')
    exact_bindings([(b['host_ip'],int(b['published']),b['target'],b['protocol']) for b in svc['ports']], address, active)
    return svc


def listeners(address, active):
    ps = '''$ErrorActionPreference='Stop'; $rows=@(Get-NetTCPConnection -State Listen | Where-Object {$_.LocalPort -eq 9200} | ForEach-Object { [pscustomobject]@{ip=$_.LocalAddress;owner=(Get-Process -Id $_.OwningProcess).ProcessName} }); ConvertTo-Json -Compress -InputObject $rows'''
    p = command(['powershell.exe','-NoProfile','-NonInteractive','-Command',ps]); require(p.returncode==0,'Could not inspect Windows listening sockets')
    rows=json.loads(p.stdout.decode('utf-8-sig'))
    expected=[(LOOP,'com.docker.backend')] + ([(address,'com.docker.backend')] if active else [])
    require(Counter((v['ip'],v['owner']) for v in rows)==Counter(expected),'Missing listener or 9200 also bound elsewhere; fail closed')


def es(address, path):
    # 强制数字目标；不用 HTTP 代理、不跟随重定向、不传凭据。WLAN 正例还绑定本机源地址。
    connection = http.client.HTTPConnection(address, PORT, timeout=6, source_address=(address,0))
    try:
        connection.request('GET',path);res=connection.getresponse()
        require(res.status==200 and res.getheader('X-Elastic-Product')=='Elasticsearch','Unexpected ES response')
        data=res.read(1024*1024+1); require(len(data)<=1024*1024,'Unexpected ES response length')
        return json.loads(data)
    finally:
        connection.close()


def identity(address):
    cluster=es(address,'/').get('cluster_uuid'); rows=es(address,'/_cat/indices?format=json&h=index,uuid')
    names=set(re.findall(r'^\s*elasticsearch-index: (rag_[a-z0-9_]+)\s*$',(ROOT/'nacos/rag-service.yaml').read_text(encoding='utf-8'),re.M))
    indices={r['index']:r['uuid'] for r in rows if r['index'] in names}
    require(cluster and cluster!='_na_' and len(names)==33 and indices.keys()==names,'Existing r01 index identities not confirmed')
    return cluster, indices


def converge(address, active):
    compose(address,active,'up','-d','--no-deps','--no-build','--pull','never','--wait','--wait-timeout','180','elasticsearch',timeout=220)


def run(action,address):
    require(os.name=='nt','Windows Docker Desktop required');canonical(address)
    cid, active=container(address,healthy=action!='down')
    if action=='down' and not active:
        print('Original loopback-only container; no changes made.');return
    # 即使 DHCP 已换址或防火墙失效也必须能撤销原地址，故撤销不依赖 guard。
    if action!='down': guard(address)
    original, target=render(address,False),render(address,True)
    require({k:v for k,v in original.items() if k not in ('ports','labels')} ==
            {k:v for k,v in target.items() if k not in ('ports','labels')}, 'Overlay changes non-publication settings')
    if action=='down':
        converge(address,False);require(not container(address)[1],'Could not restore original container'); listeners(address,False); identity(LOOP)
        print('Original loopback-only publication restored. Remove firewall rule only after this check.');return
    listeners(address,active); before=identity(LOOP)
    if active:
        require(identity(address)==before,'IP endpoint is not the original cluster/indices');guard(address)
        print(f'Verified {address}:{PORT} from this machine; original loopback, cluster and 33 indices intact.');return
    require(action=='up','Exact guarded IP has not been published')
    require(container(address)==(cid,False),'Original ES changed during preflight');guard(address)
    try:
        converge(address,True);require(container(address)[1],'New publication not confirmed'); listeners(address,True);guard(address)
        require(identity(address)==before==identity(LOOP),'ES identity drift after publication')
    except BaseException:
        # 不能证明监听或归属时，立即恢复原编排；恢复失败时不得留下带本工具标签的开放监听。
        try:
            converge(address,False)
            require(not container(address)[1], 'Rollback failed')
            listeners(address,False)
            require(identity(LOOP)==before,'Rollback data verification failed')
        except Exception as rollback_error:
            facts, = json.loads(docker('inspect','--type','container',NAME))
            labels = facts['Config']['Labels']
            if (labels.get(LABEL) == 'v1' and labels.get('com.docker.compose.project') == PROJECT
                    and labels.get('com.docker.compose.service') == 'elasticsearch'
                    and Path(labels.get('com.docker.compose.project.working_dir','')).resolve() == ROOT
                    and facts['Config']['Image'] == IMAGE and facts['State']['Running']):
                docker('stop', facts['Id'], timeout=60)
            raise Stop('Rollback not confirmed; retain firewall rules, inspect local r01 ES before restarting') from rollback_error
        raise
    print(f'Published guarded http://{address}:{PORT}; original loopback, cluster and 33 indices unchanged.')


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('action',choices=['check','up','down']);parser.add_argument('--address',required=True)
    args=parser.parse_args()
    try:run(args.action,args.address)
    except (OSError,ValueError,KeyError,TypeError,subprocess.SubprocessError,Stop) as exc:
        print('REFUSED:',str(exc) if isinstance(exc,Stop) else type(exc).__name__,file=sys.stderr);sys.exit(1)
