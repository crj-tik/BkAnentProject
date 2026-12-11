#!/bin/bash
# 只运行本机回环上的真实 Gateway/Auth 与只读验签探针，不连接已部署的环境。
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
root="$PWD"
w="$(mktemp -d)"
trap 'for pid in ${gw:-} ${auth:-} ${sink:-}; do kill "$pid" 2>/dev/null || true; done; wait 2>/dev/null || true; rm -rf -- "$w"' EXIT
logs="${BK_GATEWAY_AUTH_LOGDIR:-$(mktemp -d)}"
mkdir -p "$logs" "$w/lib"
printf '隔离验收日志目录：%s\n' "$logs"
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
jar_bin="${JAVA_HOME:+$JAVA_HOME/bin/}jar"
# 不继承真实 Spring、Auth、Dubbo、代理或其他连接配置。
java_local=(env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1 "$java_bin")
authjar="$root/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar"
gwjar="$root/gateway/target/gateway-1.0.0-SNAPSHOT.jar"
openssl rand -hex 25 > "$w/pass"
for type in auth gateway; do
    openssl genpkey -algorithm ED25519 -out "$w/$type.pem"
    openssl pkey -in "$w/$type.pem" -pubout -outform DER | base64 -w0 > "$w/$type.pub"
done
(cd "$w/lib"; "$jar_bin" xf "$authjar" BOOT-INF/lib)
cp="$w/lib/BOOT-INF/lib/*"
probe="$root/scripts/verification/GatewayAuthProbe.java"
db="jdbc:h2:file:$w/auth;MODE=MySQL;DATABASE_TO_UPPER=false"
"${java_local[@]}" -cp "$cp" "$probe" seed "$db" "$root/auth-service/src/main/resources/db/schema-h2.sql" "$w/pass" > "$logs/seed.log" 2>&1
read -r authport gwport rpcport gwmeta < <(python3 - <<'PY'
import socket
ss=[socket.socket() for _ in range(4)]
for socket_ in ss:socket_.bind(('127.0.0.1',0))
print(*(s.getsockname()[1] for s in ss))
PY
)
"${java_local[@]}" -cp "$cp" "$probe" sink "$w/auth.pub" "$w/sink.port" > "$logs/sink.log" 2>&1 & sink=$!
cat > "$w/auth.yml" <<YML
auth:
  authorization:
    enabled: true
    library-org-identities-enabled: true
    response-key-id: auth-rehearsal
    private-key-file: $w/auth.pem
    response-public-key: $(cat "$w/auth.pub")
    trusted-callers:
      gateway-rehearsal:
        service: gateway
        public-key: $(cat "$w/gateway.pub")
        operations: [RESOLVE_REQUEST_AUTHORIZATION]
        audiences: [marketing-content-service, auth-service]
YML
"${java_local[@]}" -jar "$authjar" \
  --spring.profiles.active=local --server.address=127.0.0.1 --server.port="$authport" \
  --dubbo.protocol.port="$rpcport" --spring.datasource.url="$db" --spring.sql.init.mode=never \
  --spring.config.additional-location="file:$w/auth.yml" > "$logs/auth.log" 2>&1 & auth=$!
for _ in $(seq 1 60); do
    [[ -s "$w/sink.port" ]] && break
    kill -0 "$sink" || exit 1
    sleep .25
done
sinkport=$(cat "$w/sink.port")
cat > "$w/gw.yml" <<YML
gateway:
  authorization:
    enabled: true
    key-id: gateway-rehearsal
    private-key-path: $w/gateway.pem
    authority-public-keys:
      auth-rehearsal: $(cat "$w/auth.pub")
    route-audiences:
      marketing-content-service: marketing-content-service
      auth-service: auth-service
  rate-limit:
    enabled: false
spring:
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: marketing-content-service
              uri: http://127.0.0.1:$sinkport
              predicates: [Path=/marketing/**]
            - id: auth-service
              uri: http://127.0.0.1:$authport
              predicates: [Path=/auth/**]
dubbo:
  reference:
    com.bkanent.common.rpc.AuthPermissionRpcService:
      url: "dubbo://[::1]:$rpcport/com.bkanent.common.rpc.AuthPermissionRpcService"
    com.bkanent.common.authz.AuthAuthorizationRpcService:
      url: "dubbo://[::1]:$rpcport/com.bkanent.common.authz.AuthAuthorizationRpcService?serialization=fastjson2ctor"
YML
# 等待 Auth 的原生 RPC 已监听，再启动真实网关，避免把首次重连窗口当权限拒绝。
python3 - "$rpcport" <<'PYWAIT'
import socket, sys, time
for _ in range(60):
    try:
        with socket.create_connection(("::1",int(sys.argv[1])),.6):break
    except OSError:time.sleep(.5)
else:sys.exit("Auth loopback RPC not ready")
PYWAIT
"${java_local[@]}" "-Dcom.bkanent.common.authz.AuthAuthorizationRpcService=dubbo://[::1]:$rpcport/com.bkanent.common.authz.AuthAuthorizationRpcService?serialization=fastjson2ctor" \
  -jar "$gwjar" --server.address=127.0.0.1 --server.port="$gwport" --spring.config.location=file:$w/gw.yml \
  --spring.cloud.nacos.config.enabled=false --spring.cloud.nacos.discovery.enabled=false \
  --dubbo.application.name=gateway --dubbo.registry.address=N/A --dubbo.application.qos-enable=false --dubbo.protocol.port="$gwmeta" \
   > "$logs/gateway.log" 2>&1 & gw=$!
http_ready=false
for _ in $(seq 1 70); do
    if curl --noproxy "*" --max-time 2 -sSf "http://127.0.0.1:$gwport/auth/health" >/dev/null 2>&1; then http_ready=true; break; fi
    kill -0 "$auth" && kill -0 "$gw" || exit 1
    sleep 1
done
"$http_ready" || { echo "Gateway HTTP 未就绪" >&2; exit 1; }
python3 - "$gwport" "$w/pass" <<'PY' | tee "$logs/result.log"
import json, pathlib, sys, urllib.request, urllib.error
port=int(sys.argv[1]); pw=pathlib.Path(sys.argv[2]).read_text().strip()
path='/marketing/probe/case-rights'
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
def call(method,path,body=None,token=None,spoof=False):
    h={'Content-Type':'application/json'}
    if token:h['Authorization']='Bearer '+token
    if spoof:h.update({'X-Actor-Id':'102','X-Bkanent-Authorization':'not-an-envelope'})
    r=urllib.request.Request(f'http://127.0.0.1:{port}'+path,method=method,data=json.dumps(body).encode() if body is not None else None,headers=h)
    try:
        with opener.open(r, timeout=8) as response: return response.status,json.load(response)
    except urllib.error.HTTPError as e:
        return e.code,json.load(e)
def login(username):
    s,r=call('POST','/auth/login',{'username':username,'password':pw})
    assert s==200 and r.get('success') is True,(s,r.get('code'))
    return r['data']['accessToken']
def review(token,spoof=False):return call('POST',path,{'probe':'synthetic'},token,spoof)
reviewer,broker,other,admin=[login(n) for n in ['pilot-review','pilot-agent','pilot-other','pilot-admin']]
assert review(None)[0]==401
s,allowed=review(reviewer,True)
print('reviewer',s,allowed,flush=True)
assert s==200 and allowed['actor']=='102' and allowed['department']==81 and allowed['rights'] and not allowed['publish'] and allowed['spoofRemoved']
s,agent=review(broker,True)
print('broker',s,agent,flush=True)
assert s==403 and agent['actor']=='103' and agent['broker']==401 and agent['department']==81 and not agent['rights'] and agent['publish'] and agent['spoofRemoved']
s,outsider=review(other)
print('cross-department',s,outsider,flush=True)
assert s==403 and outsider['actor']=='104' and outsider['department']==82 and outsider['rights'] and not outsider['publish']
s,r=call('PUT','/auth/authorization/users/102/roles',{'grants':[]},admin)
print('revoke',s,flush=True)
assert s==200,(s,r.get('code'))
s,revoked=review(reviewer)
print('revoked existing session',s,revoked,flush=True)
assert s==403 and not revoked['rights'] and revoked['department']==81 and revoked['revision']>allowed['revision']
print('GATEWAY_REAL_AUTH_ISOLATED_REVIEW_SCOPE_OK')
PY
