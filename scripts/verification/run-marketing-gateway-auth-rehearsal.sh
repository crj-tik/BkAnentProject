#!/bin/bash
# 仅使用本机回环和临时合成数据，不连接已部署的环境。
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
mode="${1:-probe}"
[[ $# -le 1 && ( "$mode" == "probe" || "$mode" == "--case-rights" || "$mode" == "--case-mq" || "$mode" == "--site-loss" ) ]] || exit 2
root="$PWD"
w="$(mktemp -d)"
trap 'for pid in ${gw:-} ${auth:-} ${sink:-} ${marketing:-} ${broker:-} ${ns:-}; do kill "$pid" 2>/dev/null || true; done; wait 2>/dev/null || true; rm -rf -- "$w"' EXIT
logs="${BK_GATEWAY_AUTH_LOGDIR:-$(mktemp -d)}"
mkdir -p "$logs" "$w/lib"
printf '隔离验收日志目录：%s\n' "$logs"
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
jar_bin="${JAVA_HOME:+$JAVA_HOME/bin/}jar"
# 不继承真实 Spring、Auth、Dubbo、代理或其他连接配置。
java_local=(env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1 "$java_bin")
artifact_root="${BK_GATEWAY_REHEARSAL_ARTIFACT_ROOT:-$root}"
authjar="$artifact_root/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar"
gwjar="$artifact_root/gateway/target/gateway-1.0.0-SNAPSHOT.jar"
seed_mode=()
marketing_wait=60
auth_wait=60
gateway_wait=70
if [[ "$mode" == "--site-loss" ]]; then
    [[ "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
    [[ -f "${BK_SITE_FRONTEND_DIR:?提供已核对的前端目录}/src/api/publicationLoss.ts" ]]
    java_local+=(-Xmx512m -XX:ActiveProcessorCount=3 -XX:+UseSerialGC)
    seed_mode=(site-loss)
    # 冷启动先等站内服务就绪，再启 Auth 和 Gateway；只调整演习等待，不改变任何凭据有效期。
    marketing_wait=180
    auth_wait=240
    gateway_wait=180
fi
openssl rand -hex 25 > "$w/pass"
for type in auth gateway; do
    openssl genpkey -algorithm ED25519 -out "$w/$type.pem"
    openssl pkey -in "$w/$type.pem" -pubout -outform DER | base64 -w0 > "$w/$type.pub"
done
(cd "$w/lib"; "$jar_bin" xf "$authjar" BOOT-INF/lib)
cp="$w/lib/BOOT-INF/lib/*"
probe="$root/scripts/verification/GatewayAuthProbe.java"
db="jdbc:h2:file:$w/auth;MODE=MySQL;DATABASE_TO_UPPER=false"
"${java_local[@]}" -cp "$cp" "$probe" seed "$db" "$root/auth-service/src/main/resources/db/schema-h2.sql" "$w/pass" "${seed_mode[@]}" > "$logs/seed.log" 2>&1
read -r authport gwport rpcport gwmeta marketingport marketingmeta < <(python3 - <<'PY'
import socket
ss=[socket.socket(socket.AF_INET6 if i in {2,3,5} else socket.AF_INET) for i in range(6)]
for sock in ss:sock.bind(('::1' if sock.family==socket.AF_INET6 else '127.0.0.1',0))
print(*(s.getsockname()[1] for s in ss))
PY
)
if [[ "$mode" != "probe" ]]; then
    mkdir "$w/fixture"
    if [[ "$mode" == "--site-loss" ]]; then
        "${MAVEN_BIN:-mvn}" -B -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
            "-Dtest=PublicationOnSiteDisplayTest#signedLossDetailAndDueWorkerReconcileTheSameDisplayAndReceipt" \
            -DpackagedSiteLossFixtureDir="$w/fixture" test > "$logs/fixture.log" 2>&1
    else
        "${MAVEN_BIN:-mvn}" -B -pl marketing-content-service -am \
            -Dsurefire.failIfNoSpecifiedTests=false \
            -Dtest=TradeMarketingDraftHttpTest#exportSyntheticCaseForPackagedGatewayAuthRehearsal \
            -DpackagedCaseFixtureDir="$w/fixture" test > "$logs/fixture.log" 2>&1
    fi
    marketingdb="jdbc:h2:file:$w/marketing;MODE=MySQL"
    "${java_local[@]}" -cp "$cp" org.h2.tools.RunScript -url "$marketingdb" -user sa -script "$w/fixture/fixture.sql"
    printf '%s\n' '{}' > "$w/marketing.yml"
    h2=( "$w"/lib/BOOT-INF/lib/h2-*.jar )
    [[ "${#h2[@]}" -eq 1 && -f "${h2[0]}" ]]
    mq_flags=(--marketing.campaign.publication-mq.enabled=false)
    if [[ "$mode" == "--case-mq" ]]; then
        source "$root/scripts/verification/marketing-case-loopback-broker.sh"
        start_case_loopback_broker
        mq_flags=(--marketing.campaign.publication-mq.enabled=true
            "--marketing.campaign.publication-mq.namesrv-address=$namesrv"
            "--marketing.campaign.publication-mq.topic=$topic"
            "--marketing.campaign.publication-mq.producer-group=$topic")
    fi
    args=()
    # 固定所有未参与本次证明的依赖到已关闭的回环端口，防止请求走到真实下游。
    for rpc in ListingBusinessSourceRpcService ListingMasterRpcService AuthPermissionRpcService A2aBeaconRpcService MediaWorkerRpcService MemoryRpcService MemoryV2RpcService NotificationRpcService; do
        name="com.bkanent.common.rpc.$rpc"
        args+=("-D$name=dubbo://[::1]:1/$name?check=false&lazy=true")
    done
    "${java_local[@]}" "${args[@]}" "-Dloader.path=${h2[0]}" \
        -cp "$artifact_root/marketing-content-service/target/marketing-content-service-1.0.0-SNAPSHOT.jar" \
        org.springframework.boot.loader.launch.PropertiesLauncher \
        --spring.config.location="file:$w/marketing.yml" --server.address=127.0.0.1 --server.port="$marketingport" \
        --spring.application.name=marketing-content-service --spring.datasource.url="$marketingdb" \
        --spring.datasource.username=sa --spring.datasource.password= --spring.sql.init.mode=never \
        --spring.cloud.nacos.config.enabled=false --spring.cloud.nacos.discovery.enabled=false \
        --spring.cloud.nacos.config.import-check.enabled=false --spring.cloud.service-registry.auto-registration.enabled=false \
        --spring.autoconfigure.exclude=com.alibaba.cloud.ai.a2a.autoconfigure.nacos.NacosA2aRegistryAutoConfiguration,com.alibaba.cloud.ai.a2a.autoconfigure.nacos.NacosA2aDiscoveryAutoConfiguration \
        --dubbo.application.name=marketing-content-service --dubbo.registry.address=N/A \
        --dubbo.consumer.check=false --dubbo.consumer.lazy=true --dubbo.application.qos-enable=false --dubbo.protocol.port="$marketingmeta" \
        --marketing.campaign.dispatch-enabled=false "${mq_flags[@]}" \
        --marketing.campaign.xiaohongshu.login.enabled=false --marketing.campaign.xiaohongshu.delivery.enabled=false \
        --marketing.publication-loss.worker-enabled=false --marketing.publication-loss.notices-enabled=false \
        --marketing.authorization.enabled=true --marketing.authorization.audience=marketing-content-service \
        --marketing.authorization.authority-public-keys.auth-rehearsal="$(cat "$w/auth.pub")" \
        --spring.ai.deepseek.api-key=synthetic-loopback --spring.ai.deepseek.base-url=http://127.0.0.1:1 \
        --management.health.elasticsearch.enabled=false \
        --a2a.memory.key-id=isolated-marketing --a2a.memory.private-key-file="$w/gateway.pem" \
        > "$logs/marketing.log" 2>&1 & marketing=$!
    sinkport=$marketingport
else
    "${java_local[@]}" -cp "$cp" "$probe" sink "$w/auth.pub" "$w/sink.port" > "$logs/sink.log" 2>&1 & sink=$!
fi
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
start_auth() {
    "${java_local[@]}" -jar "$authjar" \
      --spring.profiles.active=local --server.address=127.0.0.1 --server.port="$authport" \
      --dubbo.protocol.port="$rpcport" --spring.datasource.url="$db" --spring.sql.init.mode=never \
      --spring.config.additional-location="file:$w/auth.yml" > "$logs/auth.log" 2>&1 & auth=$!
}
if [[ "$mode" != "--site-loss" ]]; then start_auth; fi
if [[ "$mode" != "probe" ]]; then
    marketing_ready=false
    for _ in $(seq 1 "$marketing_wait"); do
        if curl --noproxy '*' --max-time 2 -fsS "http://127.0.0.1:$sinkport/marketing/health" > /dev/null 2>&1; then marketing_ready=true; break; fi
        kill -0 "$marketing" || exit 1
        sleep 1
    done
    "$marketing_ready" || { echo "Marketing HTTP 未就绪" >&2; exit 1; }
else
    for _ in $(seq 1 60); do
        [[ -s "$w/sink.port" ]] && break
        kill -0 "$sink" || exit 1
        sleep .25
    done
    sinkport=$(cat "$w/sink.port")
fi
if [[ "$mode" == "--site-loss" ]]; then start_auth; fi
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
python3 - "$rpcport" "$auth_wait" <<'PYWAIT'
import socket, sys, time
for _ in range(int(sys.argv[2])):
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
for _ in $(seq 1 "$gateway_wait"); do
    if curl --noproxy "*" --max-time 2 -sSf "http://127.0.0.1:$gwport/auth/health" >/dev/null 2>&1; then http_ready=true; break; fi
    kill -0 "$auth" && kill -0 "$gw" || exit 1
    sleep 1
done
"$http_ready" || { echo "Gateway HTTP 未就绪" >&2; exit 1; }
if [[ "$mode" == "--site-loss" ]]; then
    env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 "${NODE_BIN:-node}" "$root/scripts/verification/frontend-site-loss-probe.mjs" \
        "$gwport" "$w/pass" "$w/fixture/target.json" "$BK_SITE_FRONTEND_DIR" | tee "$logs/result.log"
    exit 0
fi
if [[ "$mode" != "probe" ]]; then
    python3 "$root/scripts/verification/marketing-case-rights-rehearsal.py" \
        "$gwport" "$marketingport" "$w/pass" "$w/fixture/target.json" "$w/result.json" "$mode" | tee "$logs/result.log"
    # 停止应用后独立读回原始持久化记录，不把 HTTP 200 作为写入证明。
    kill "$marketing"
    wait "$marketing" || true
    marketing=
    "${java_local[@]}" -cp "$cp" "$probe" ledger "$marketingdb" "$w/result.json" | tee -a "$logs/result.log"
    if [[ "$mode" == "--case-mq" ]]; then
        "${mq_java[@]}" "$root/scripts/verification/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" "$w/result.json" \
            > "$logs/mq-readback.log" 2>&1
        grep -Fx 'PACKAGED_CASE_MQ_RECEIPT_READBACK_OK' "$logs/mq-readback.log"
    fi
    exit
fi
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
