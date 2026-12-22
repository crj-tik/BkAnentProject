"""仅校验本机 r01 独立业务 MinIO；通过标准库对回环 S3 请求签名。"""
import argparse
import hashlib
import hmac
import http.client
import json
from pathlib import Path
import secrets
import subprocess
import sys
import uuid
from datetime import datetime, timezone
from xml.etree import ElementTree


ROOT = Path(__file__).resolve().parents[2]
COMPOSE = ['docker', 'compose', '--project-directory', '.', '--env-file', '.env', '-p',
           'bk-rag-dev-r01', '-f', 'docker-compose.r01.yml']
PIN = 'minio/minio@sha256:14cea493d9a34af32f524e538b8346cf79f3321eff8e708c1e2960462bd8936e'


def require(condition, why):
    if not condition:
        raise RuntimeError(why)


def capture(args):
    result = subprocess.run(args, cwd=ROOT, capture_output=True, check=False, timeout=60)
    require(result.returncode == 0, 'targeted local configuration or inspection failed')
    return result.stdout


def sign(key, message):
    return hmac.digest(key, message.encode('ascii'), 'sha256')


def request(method, path, auth=None, data=b'', query='', port=19000, extra=None):
    host = f'127.0.0.1:{port}'
    headers = {'host': host, **(extra or {})}
    if auth:
        user, secret = auth
        when = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
        date = when[:8]
        digest = hashlib.sha256(data).hexdigest()
        headers.update({'x-amz-content-sha256': digest, 'x-amz-date': when})
        signed = ';'.join(sorted(headers))
        canonical = '\n'.join([method, path, query, ''.join(f'{k}:{headers[k]}\n' for k in sorted(headers)), signed, digest])
        scope = f'{date}/us-east-1/s3/aws4_request'
        text = '\n'.join(('AWS4-HMAC-SHA256', when, scope, hashlib.sha256(canonical.encode()).hexdigest()))
        key = ('AWS4' + secret).encode()
        for part in (date, 'us-east-1', 's3', 'aws4_request'):
            key = sign(key, part)
        headers['Authorization'] = (f'AWS4-HMAC-SHA256 Credential={user}/{scope}, '
                                    f'SignedHeaders={signed}, Signature={sign(key, text).hex()}')
    conn = http.client.HTTPConnection('127.0.0.1', port, timeout=10)
    try:
        conn.request(method, path + ('?' + query if query else ''), body=data, headers=headers)
        response = conn.getresponse()
        return response.status, response.read(32768), response.getheader('ETag')
    finally:
        conn.close()


def denied(reply, why):
    status, body, _ = reply
    require(status == 403 and ElementTree.fromstring(body).findtext('Code') == 'AccessDenied', why)


def verify(read_only=False):
    # 不回显 compose config；使用实际插值及根 .env 的优先顺序，不另写解析器或传递含密 argv。
    cfg = json.loads(capture(COMPOSE + ['config', '--format', 'json', 'minio', 'minio-init']))
    server = cfg['services']['minio']
    env = cfg['services']['minio-init']['environment']
    root = (env['MINIO_ROOT_USER'], env['MINIO_ROOT_PASSWORD'])
    app = (env['CONFIGURED_APP_USER'] or env['MINIO_ACCESS_KEY'],
           env['CONFIGURED_APP_SECRET'] or env['MINIO_SECRET_KEY'])
    bucket = env['MINIO_BUCKET']
    require(root[0] != app[0] and root[1] != app[1], 'application must not reuse root credentials')
    cid = capture(COMPOSE + ['ps', '-q', 'minio']).decode().strip()
    require(len(cid) in (12, 64), 'expected exactly one running MinIO service')
    live, = json.loads(capture(['docker', 'inspect', cid]))
    labels = live['Config']['Labels']
    require(labels['com.docker.compose.project'] == 'bk-rag-dev-r01'
            and labels['com.docker.compose.service'] == 'minio'
            and Path(labels['com.docker.compose.project.working_dir']).resolve() == ROOT, 'unexpected MinIO owner')
    require(live['Config']['Image'] == server['image'] == PIN and live['State']['Health']['Status'] == 'healthy',
            'unexpected server image or health')
    require(live['HostConfig']['PortBindings'] == {
        '9000/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '19000'}],
        '9001/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '19001'}]}, 'unexpected port bindings')
    require(any(m['Destination'] == '/data' and m.get('Name') == 'bk-rag-infra-r01_minio-data'
                for m in live['Mounts']), 'unexpected data volume')
    require('bk-rag-dev-r01_bk' in live['NetworkSettings']['Networks'], 'unexpected network')
    require(request('GET', '/minio/health/ready')[0] == request('GET', '/', port=19001)[0] == 200, 'loopback API/console')
    require(request('HEAD', f'/{bucket}', app)[0] == 200, 'application bucket HEAD')
    if read_only:
        print('PASS: original business volume, loopback API/console and scoped application bucket HEAD.')
        return
    status, versioning, _ = request('GET', f'/{bucket}', root, query='versioning=')
    require(status == 200 and ElementTree.fromstring(versioning).find('{*}Status') is None,
            'cannot safely clean up a versioned bucket; no probe written')
    probe = uuid.uuid4()
    prefix = f'/{bucket}/1/{uuid.uuid4()}/{probe}'
    target = prefix + '/v1.png'
    body = secrets.token_bytes(32)
    # If-None-Match 排除覆盖；只有内容匹配时才允许清理；后续探针不创建第二个对象。
    require(request('HEAD', target, root)[0] == 404, 'probe object already exists')
    try:
        require(request('PUT', target, app, data=body, extra={'if-none-match': '*'})[0] == 200, 'scoped application PUT')
        status, received, _ = request('GET', target, app)
        require(status == 200 and received == body, 'scoped application GET did not match')
        denied(request('GET', target), 'anonymous object read not denied')
        denied(request('GET', f'/{bucket}/unrelated-{probe}/v1.png', app), 'out-of-scope prefix not denied')
        denied(request('GET', prefix + '/v1.txt', app), 'out-of-scope suffix not denied')
        denied(request('GET', f'/bk-minio-probe-{probe.hex}/', app, query='list-type=2'), 'unrelated bucket not denied')
        denied(request('DELETE', target, app), 'application DELETE not denied')
        # 故意传入错误的测试值；已有用户不能被 user add 重置，失败后原凭据仍须读出同一内容。
        bad = subprocess.run(COMPOSE + ['run', '--rm', '--no-deps', '-T', '--pull', 'never', '-e',
                             'CONFIGURED_APP_SECRET=invalid-r01-probe-only', 'minio-init'],
                             cwd=ROOT, capture_output=True, timeout=60)
        require(bad.returncode != 0 and b'existing credentials did not authenticate' in bad.stderr + bad.stdout,
                'wrong existing credentials were not rejected as expected')
        require(request('GET', target, app)[:2] == (200, body), 'original credentials changed')
    finally:
        status, current, tag = request('GET', target, root)
        if status != 404:
            require(status == 200 and current == body and tag, 'refused to remove unconfirmed object')
            require(request('DELETE', target, root, extra={'if-match': tag})[0] == 204, 'probe cleanup')
        require(request('HEAD', target, root)[0] == 404, 'probe still exists')
    print('PASS: loopback API/console, data volume, bucket HEAD, scoped PUT/GET, anonymous/prefix/suffix/other-bucket/DELETE denial, wrong-password refusal, original credentials and cleanup.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--read-only', action='store_true', help='只核对归属、健康和应用身份的桶访问')
    try:
        verify(parser.parse_args().read_only)
    except RuntimeError as exc:
        sys.exit(f'MinIO acceptance failed: {exc}')
    except Exception as exc:
        # 第三方错误可能含请求或环境值；只报告类型。
        sys.exit(f'MinIO acceptance failed: {type(exc).__name__}')
