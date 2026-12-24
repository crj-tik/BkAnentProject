#!/usr/bin/env bash
# 仅以本机真实制品验证本人复盘；独立数据库、Redis、服务签名和合成用户与任何部署环境无关。
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
root=$PWD
p="$root/scripts/verification"
mode="${1:---both}"
[[ $# -le 1 && ( "$mode" == --both || "$mode" == --simulated || "$mode" == --http-source-denied || "$mode" == --analytics-compat || "$mode" == --studio-entry-identity || "$mode" == --studio-interview-turns || "$mode" == --interview-browser-auth || "$mode" == --interview-agent-privacy || "$mode" == --authorization-lifecycle || "$mode" == --studio-protected-assets ) ]] || exit 64
[[ "${BK_REVIEW73_ISOLATED_NATIVE:-0}" == 1 ]] || { echo '拒绝：仅限已获准隔离回环验收。' >&2; exit 64; }
[[ "${BK_UVPC114_NATIVE:-0}" != 1 || "$mode" == --interview-agent-privacy ]] || exit 64
[[ "${BK_UVPC114_CONTROL_NATIVE:-0}" != 1 || ( "${BK_UVPC114_NATIVE:-0}" == 1 && "$mode" == --interview-agent-privacy ) ]] || exit 64
[[ "${BK_INTERVIEW_ADMIN_TICKET_MIGRATION_ONLY:-0}" == 0 || ( "${BK_INTERVIEW_ADMIN_TICKET_MIGRATION_ONLY:-0}" == 1
    && "$mode" == --interview-browser-auth && "${BK_UVPC83_INTERVIEW_BROWSER_NATIVE:-0}" == 1 ) ]] || exit 64
artifact_root="$(realpath "${BK_REVIEW73_ARTIFACT_ROOT:-$root}")"
# 旧041e7分组曾真实通过原政策11.6；新策略收紧持票人撤票后不再是同等安全回滚组。
# 即使当前为合成隔离，也不得把该旧制品重新启动作为新策略回滚验收。
if [[ "${BK_UVPC116_NATIVE:-0}" == 1 || "${BK_UVPC116_FRESH_ONLY:-0}" == 1 ]]; then
    echo 'UVPC116_HISTORICAL_ROLLBACK_GROUP_NOT_EQUAL_UNDER_CREATOR_ONLY_TICKET_POLICY' >&2
    exit 64
fi
if [[ "${BK_UVPC_TICKET_SCOPE_NATIVE:-0}" == 1 ]]; then
    [[ "$mode" == --interview-agent-privacy && "${BK_UVPC114_NATIVE:-0}" == 1 && "${BK_UVPC114_CONTROL_NATIVE:-0}" == 1 ]]
fi
if [[ "$mode" == --studio-protected-assets ]]; then
    [[ "${BK_STUDIO53_PROTECTED_NATIVE:-0}" == 1 ]] || exit 64
fi
front=
if [[ "$mode" == --studio-interview-turns ]]; then
    [[ "${BK_STUDIO52_INTERVIEW_NATIVE:-0}" == 1 ]] || exit 64
    old_interview="$(realpath "${BK_STUDIO52_OLD_INTERVIEW_JAR:?提供独立原 Interview 制品}")"
    [[ -f "$old_interview" && "$old_interview" != "$(realpath "$artifact_root/interview-service/target/interview-service-1.0.0-SNAPSHOT.jar")" ]]
    [[ "${BK_STUDIO52_OLD_INTERVIEW_SHA:-}" =~ ^[0-9a-f]{64}$ &&
       "$(sha256sum "$old_interview" | cut -d' ' -f1)" == "$BK_STUDIO52_OLD_INTERVIEW_SHA" ]]
fi
if [[ "$mode" == --analytics-compat ]]; then
    analytics_callbacks="$(realpath "${BK_REVIEW72_CALLBACK_RESULT:?提供受控工具回调 JSON 结果}")"
    [[ -s "$analytics_callbacks" && -f "$analytics_callbacks" ]]
fi
if [[ "$mode" == --authorization-lifecycle ]]; then
    [[ "${BK_UVPC111_AUTHORIZATION_NATIVE:-0}" == 1 ]] || exit 64
fi
if [[ "$mode" == --interview-agent-privacy ]]; then
    [[ "${BK_UVPC84_INTERVIEW_AGENT_NATIVE:-0}" == 1 ]] || exit 64
fi
if [[ "$mode" == --interview-browser-auth ]]; then
    [[ "${BK_UVPC83_INTERVIEW_BROWSER_NATIVE:-0}" == 1 ]] || exit 64
    front="$(realpath "${BK_REVIEW73_FRONTEND_DIR:?提供确切前端验收源码}")"
    [[ -s "$front/src/views/InterviewSessionView.vue" && -f "$front/node_modules/vite/bin/vite.js" ]]
    : "${PLAYWRIGHT_MODULE:?需要已验证的本机 Playwright 入口}" "${CHROMIUM_BIN:?需要本机 Chromium}"
    [[ -r "${PLAYWRIGHT_MODULE#file://}" && -x "$CHROMIUM_BIN" ]]
fi
if [[ "$mode" != --http-source-denied && "$mode" != --analytics-compat && "$mode" != --studio-entry-identity && "$mode" != --studio-interview-turns && "$mode" != --interview-browser-auth && "$mode" != --interview-agent-privacy && "$mode" != --authorization-lifecycle && "$mode" != --studio-protected-assets ]]; then
    front="$(realpath "${BK_REVIEW73_FRONTEND_DIR:?提供已验复盘前端候选}")"
    [[ -s "$front/tests/store-review-73-signed-gateway.browser.mjs" && -f "$front/node_modules/vite/bin/vite.js" ]]
    : "${PLAYWRIGHT_MODULE:?需要本机 Playwright 入口}" "${CHROMIUM_BIN:?需要本机 Chromium}"
    [[ -r "${PLAYWRIGHT_MODULE#file://}" && -x "$CHROMIUM_BIN" ]]
fi
products=(auth-service agent-service platform-operations-service gateway listing-master-service)
[[ "$mode" != --studio-interview-turns && "$mode" != --interview-browser-auth ]] || products=(auth-service gateway interview-service)
[[ "$mode" != --authorization-lifecycle ]] || products=(auth-service gateway)
[[ "$mode" != --interview-agent-privacy ]] || products=(auth-service gateway agent-service interview-service memory-service)
[[ "$mode" != --studio-protected-assets ]] || products=(auth-service gateway agent-service listing-master-service marketing-content-service interview-service)
for pkg in "${products[@]}"; do
    [[ -s "$artifact_root/$pkg/target/$pkg-1.0.0-SNAPSHOT.jar" ]] || { printf '缺少本地打包制品 %s\n' "$pkg" >&2; exit 66; }
done
logs_parent="$(realpath "${BK_REVIEW73_LOG_PARENT:-/tmp}")"
logs="$(mktemp -d "$logs_parent/review73-signed-logs.XXXXXXXX")"
scratch="$(realpath "${BK_REVIEW73_TMP_PARENT:-/tmp}")"
w="$(mktemp -d "$scratch/review73-signed-runtime.XXXXXXXX")"
printf 'UREVIEW73_LOCAL_LOGS %s\n' "$logs"
declare -A children=()
redis_pid=; sale_mysql_pid=
cleanup() {
    local rc=$? pid phase limit pending
    trap - EXIT INT TERM
    local -A ours=()
    for pid in "${children[@]}" "${redis_pid:-}" "${sale_mysql_pid:-}"; do
        [[ "$pid" =~ ^[1-9][0-9]*$ ]] && ours["$pid"]=1
    done
    # 先停本次登记的 HTTP/前端子进程，再由标准本机管理端关库。
    for pid in "${children[@]}"; do kill "$pid" 2>/dev/null || true; done
    if [[ -n "${sale_mysql_pid:-}" && -n "${mysql_root_pw:-}" ]]; then
        # 优先由标准本机实例正常关库；失败仍只清理本轮登记的 PID。
        timeout 12 "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults --protocol=TCP \
          --host=127.0.0.1 --port="$mysql_port" -uroot shutdown >> "$logs/cleanup.log" 2>&1 || true
    fi
    pending=0
    for phase in TERM KILL; do
        for pid in $(jobs -pr; jobs -ps); do
            if [[ "${ours[$pid]:-0}" == 1 ]]; then kill -s "$phase" "$pid" 2>/dev/null || true; fi
        done
        limit=$((SECONDS+20))
        while :; do
            pending=0
            for pid in $(jobs -pr; jobs -ps); do
                if [[ "${ours[$pid]:-0}" == 1 ]]; then pending=1; break; fi
            done
            (( pending == 0 || SECONDS >= limit )) && break
            sleep .2
        done
        (( pending == 0 )) && break
    done
    if (( pending == 0 )); then
        for pid in "${!ours[@]}"; do wait "$pid" 2>/dev/null || true; done
        rm -rf -- "$w"
    else
        echo 'REVIEW73_OWNED_PROCESSES_NOT_CLEANED' >&2
        (( rc != 0 )) || rc=70
    fi
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

read -r redisport authport authrpc agentport agentrpc platformport platformrpc listingport listingrpc gwport gwrpc viteport < <(python3 - <<'PY'
import socket
rpc = {2,4,6,8,10}
sockets = []
for i in range(12):
    s = socket.socket(socket.AF_INET6 if i in rpc else socket.AF_INET)
    s.bind(("::1" if i in rpc else "127.0.0.1", 0))
    sockets.append(s)
print(*(s.getsockname()[1] for s in sockets))
PY
)
native_auth=true; native_listing=true; native_customer=false; native_internal=true
source "$p/packaged-sale-native-mysql.sh"
source "$p/packaged-sale-runtime.sh"
start_sale_mysql
if [[ "${BK_INTERVIEW_ADMIN_TICKET_MIGRATION_ONLY:-0}" == 1 ]]; then
    echo INTERVIEW_ADMIN_TICKET_MIGRATION_ONLY_COMPLETE_NO_APPLICATIONS_STARTED
    exit 0
fi
if [[ "$mode" == --interview-browser-auth ]]; then
    [[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/interview-credential-revoke-all-auth.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_interview < "$root/docker/mysql/checks/interview-ticket-revocation-actor.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code='interview.credential.revoke.all'")" == 0 ]]
    [[ "$(sale_mysql_root bk_interview -e 'SELECT COUNT(*) FROM interview_participant_ticket')" == 0 ]]
    echo INTERVIEW_ADMIN_TICKET_FRESH303_ZERO_DEFAULT_GRANT_AND_EMPTY_TICKET_OK
fi
if [[ "${BK_UVPC116_FRESH_ONLY:-0}" == 1 ]]; then
    [[ "${BK_UVPC116_NATIVE:-0}" == 1 ]]
    [[ "$(sale_mysql_root bk_agent < "$root/docker/mysql/checks/agent-original-authorization-stop.sql")" == 1 ]]
    echo UVPC116_REAL_FULL_FRESH_300_MANIFEST_AND_NEW_NULLABLE_COLUMN_OK
    exit 0
fi
# 确认仅为本轮 fresh 受管库：初始纯角色未切换，真实管理员角色已准备且无人绑定。
[[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT_WS(':',@@bind_address,
 (SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
 (SELECT COUNT(*) FROM auth_role WHERE role_code='PLATFORM_ADMIN' AND role_type='MANAGEMENT' AND active=1 AND deleted=0 AND assignable=0),
 (SELECT COUNT(*) FROM auth_user_role u JOIN auth_role r ON r.id=u.role_id WHERE r.role_code='PLATFORM_ADMIN'),
 (SELECT COUNT(*) FROM auth_role r JOIN auth_role_permission rp ON r.id=rp.role_id
  JOIN auth_permission p ON p.permission_code=rp.permission_code
  WHERE r.role_code='PLATFORM_ADMIN' AND p.permission_code='auth.users.manage' AND p.active=1))")" == '127.0.0.1:0:1:0:1' ]]
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
jar_bin="${JAVA_HOME:+$JAVA_HOME/bin/}jar"
java_env=(env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1)
java_local=("${java_env[@]}" "$java_bin" -Xmx420m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC)
authjar="$artifact_root/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar"
mkdir "$w/auth-lib"
(cd "$w/auth-lib"; "$jar_bin" xf "$authjar" BOOT-INF/lib)
openssl rand -hex 26 > "$w/review73-pass"
(
    "${java_env[@]}" BK_REVIEW73_ISOLATED_NATIVE=1 "$java_bin" -cp "$w/auth-lib/BOOT-INF/lib/*" \
      "$p/StoreReview73SeedPassword.java" "$w/review73-pass"
    if [[ "$mode" == --authorization-lifecycle || "$mode" == --interview-browser-auth || "${BK_UVPC114_CONTROL_NATIVE:-0}" == 1 ]]; then
        # 只保留 fresh 受管管理员角色原本已有的两项管理权限，绝不新增权限目录或真实账号关系。
        [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission rp JOIN auth_role r ON r.id=rp.role_id JOIN auth_permission p ON p.permission_code=rp.permission_code WHERE r.role_code='PLATFORM_ADMIN' AND p.active=1 AND rp.permission_code IN ('auth.roles.manage','auth.users.manage')")" == 2 ]]
        sed "s/permission_code<>'auth.users.manage'/permission_code NOT IN ('auth.users.manage','auth.roles.manage')/" "$p/store-review73-synthetic-auth.sql"
    else
        cat "$p/store-review73-synthetic-auth.sql"
    fi
) | sale_mysql_root bk_auth > "$logs/seed-counts.log"
manager_ops='business.review.create.store,business.review.observation.read.store,business.review.plan.confirm.store,business.review.plan.write.store,business.review.read.store'
admin_ops=auth.users.manage
[[ "$mode" != --authorization-lifecycle && "$mode" != --interview-browser-auth && "${BK_UVPC114_CONTROL_NATIVE:-0}" != 1 ]] || admin_ops=auth.roles.manage,auth.users.manage
diff -u <(printf '87007301\t%s\n87007302\tbusiness.review.read.store\n87007303\t%s\n87007304\t%s\n' "$manager_ops" "$manager_ops" "$admin_ops") "$logs/seed-counts.log"
[[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT_WS(':',
 (SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
 (SELECT COUNT(*) FROM user_account a JOIN auth_user_authorization_state s ON s.user_id=a.id
  JOIN auth_user_role u ON u.user_id=a.id JOIN auth_role r ON r.id=u.role_id
  JOIN auth_role_permission rp ON rp.role_id=r.id JOIN auth_permission p ON p.permission_code=rp.permission_code
  WHERE a.id=87007304 AND a.username='review73-admin' AND a.tenant_code='review73fixture'
    AND a.deleted=0 AND a.account_status='ACTIVE' AND a.business_admin=0 AND s.status='ACTIVE'
    AND u.active=1 AND u.valid_from IS NULL AND u.valid_until IS NULL
    AND r.role_code='PLATFORM_ADMIN' AND r.active=1 AND r.deleted=0 AND p.permission_code='auth.users.manage' AND p.active=1),
 (SELECT COUNT(*) FROM auth_user_store_identity WHERE user_id=87007304),
 (SELECT COUNT(*) FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
  WHERE m.user_id=87007304 AND m.status='ACTIVE' AND o.org_type='STORE'))")" == '1:1:0:0' ]]
echo 'UREVIEW73_PURE_ROLE_EXACT_REAL_ADMIN_FIXTURE_OK'
if [[ "$mode" == --analytics-compat ]]; then
    # 在本轮 fresh 库内追加合成分析账号；保留原来的纯角色验证及权限点。
    test "$(
      (
        "${java_env[@]}" BK_REVIEW73_ISOLATED_NATIVE=1 "$java_bin" -cp "$w/auth-lib/BOOT-INF/lib/*" \
          "$p/StoreReview73SeedPassword.java" "$w/review73-pass"
        cat "$p/store-review72-analytics-auth.sql"
      ) | sale_mysql_root bk_auth
    )" = '8:7:6:2:0'
    sale_mysql_root bk_platform_operations < "$p/store-review72-analytics-fixture.sql"
    echo 'UREVIEW72_PURE_EXISTING_ANALYTICS_PERMISSION_FIXTURE_OK'
fi
[[ "$(sale_mysql_root bk_platform_operations -e 'SELECT COUNT(*) FROM store_review_matter')" == 0 ]]
platform_pw="$(openssl rand -hex 32)"
source_pw="$(openssl rand -hex 32)"
sale_mysql_root <<SQL
CREATE USER 'bk_review73_platform'@'127.0.0.1' IDENTIFIED BY '$platform_pw';
CREATE USER 'bk_review73_sources'@'127.0.0.1' IDENTIFIED BY '$source_pw';
GRANT SELECT,INSERT,UPDATE,DELETE ON bk_platform_operations.* TO 'bk_review73_platform'@'127.0.0.1';
GRANT SELECT ON bk_platform_operations.knowledge_interview_public_source_v1 TO 'bk_review73_sources'@'127.0.0.1';
SQL
platformdb="jdbc:mysql://127.0.0.1:$mysql_port/bk_platform_operations?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"

for key in auth gateway agent platform listing; do
    openssl genpkey -algorithm ED25519 -out "$w/$key.pem"
    openssl pkey -in "$w/$key.pem" -pubout -outform DER | base64 -w0 > "$w/$key.pub"
done
redis_input="${BK_SALE_REDIS_SERVER:?提供已验本机 Redis 服务器}"
redis_bin="$(realpath "$(dirname "$redis_input")")/$(basename "$redis_input")"
[[ -f "$redis_bin" && -x "$redis_bin" && "$(basename "$redis_bin")" == redis-server ]]
redis_writer="$(openssl rand -hex 32)"
redis_reader="$(openssl rand -hex 32)"
token_redis="$(openssl rand -hex 32)"
cat > "$w/redis.conf" <<REDIS
bind 127.0.0.1
port $redisport
protected-mode yes
save ""
appendonly no
dir $w
user default off
user authz-writer on >$redis_writer ~authz:*:head ~authz:*:snapshot:* ~authz:*:fence ~authz:{active}:actors &authz:versions +eval +evalsha +time +hmget +get +exists +set +expireat +hset +zremrangebyscore +zscore +zcard +zadd +expire +zrange +publish +ping +hello +client|setname
user agent-authz-reader on >$redis_reader ~authz:*:head &authz:versions +get +mget +subscribe +unsubscribe +ping +hello +client|setname
user review73-token on >$token_redis ~auth:token:revoked:* +exists +set +ping +hello +client|setname
REDIS
if [[ "$mode" == --analytics-compat ]]; then
    ranking_secret="$(openssl rand -hex 32)"
    printf '%s\n' "$ranking_secret" > "$w/review72-ranking-pass"
    cat >> "$w/redis.conf" <<REDIS
user review72-ranking on >$ranking_secret ~platform-operations:review72:* +exists +del +zadd +zcard +zrevrange +expire +pexpire +ttl +pttl +ping +hello +select +client|setname
REDIS
fi
start_sale_redis warm
if [[ "$mode" == --studio-interview-turns || "$mode" == --interview-browser-auth || "$mode" == --interview-agent-privacy ]]; then
    source "$p/packaged-studio52-native.sh"
    interview52_prepare
fi
if [[ "$mode" == --interview-agent-privacy ]]; then
    source "$p/packaged-uvpc84-native.sh"
    uvpc84_prepare
fi
if [[ "$mode" == --studio-protected-assets ]]; then
    source "$p/packaged-studio53-native.sh"
    studio53_prepare
fi

cat > "$w/auth.yml" <<YML
spring:
  data:
    redis:
      host: 127.0.0.1
      port: $redisport
      username: review73-token
      password: $token_redis
auth:
  token:
    secret: $(openssl rand -hex 48)
    allow-random-secret: false
    revocation:
      provider: redis
  a2a:
    response-key-id: auth-rehearsal
    response-private-key-file: $w/auth.pem
  authorization:
    enabled: true
    library-org-identities-enabled: true
    response-key-id: auth-rehearsal
    private-key-file: $w/auth.pem
    response-public-key: $(cat "$w/auth.pub")
    redis:
      enabled: true
      protected-writer-configured: true
      host: 127.0.0.1
      port: $redisport
      username: authz-writer
      password: $redis_writer
      tls: false
    trusted-callers:
      gateway-rehearsal:
        service: gateway
        public-key: $(cat "$w/gateway.pub")
        operations: [RESOLVE_REQUEST_AUTHORIZATION]
        audiences: [auth-service, agent-service, platform-operations-service, listing-master-service${interview52_audience:-}${studio53_audiences:-}]
      agent-rehearsal:
        service: agent-service
        public-key: $(cat "$w/agent.pub")
        operations: [BIND_EXECUTION, REFRESH_AUTHORIZATION]
        audiences: [agent-service]
${uvpc84_auth_acl:-}
${uvpc84_auth_memory:-}
YML
cat > "$w/agent.yml" <<YML
agent:
  async-runtime:
    enabled: false
  authorization:
    enabled: true
    caller-service: agent-service
    key-id: agent-rehearsal
    private-key-path: $w/agent.pem
    public-key: $(cat "$w/agent.pub")
    audience: agent-service
    authority-public-keys: {auth-rehearsal: $(cat "$w/auth.pub")}
    redis:
      protected-reader-configured: true
      host: 127.0.0.1
      port: $redisport
      username: agent-authz-reader
      password: $redis_reader
      tls: false
  memory:
    base-url: http://127.0.0.1:1
  memory-v2:
    key-id: agent-rehearsal
    private-key-file: $w/agent.pem
    base-url: http://127.0.0.1:1
  distributed:
    discovery-enabled: false
    catalog:
      strict-nacos: false
    rate-limit:
      enabled: false
    stream:
      provider: memory
    agents:
      platform-operations-agent:
        agent-id: platform-operations-agent
        name: platform-operations-agent
        runtime-provider: official
        service-id: platform-operations-service
        base-url: http://127.0.0.1:$platformport
        agent-card-path: /.well-known/agent.json
        a2a-path: /a2a
        supported-domains: [platform-operations]
service:
  identity:
    key-id: agent-rehearsal
    private-key-file: $w/agent.pem
a2a:
  auth:
    response-key-id: auth-rehearsal
    response-public-key: $(cat "$w/auth.pub")
  # 与既有原生 Agent 启动方式一致：A2A 与 Supervisor Memory 配置各自校验本轮服务身份。
  memory:
    key-id: agent-rehearsal
    private-key-file: $w/agent.pem
YML
cat > "$w/platform.yml" <<YML
spring:
  ai:
    alibaba:
      a2a:
        server:
          enabled: true
          message-url: /a2a
          card:
            name: platform-operations-agent
            url: http://127.0.0.1:$platformport
  mcp:
    server:
      enabled: false
knowledge:
  datasource:
    primary: {url: "$platformdb", username: bk_review73_platform, password: "$platform_pw"}
    source: {url: "$platformdb", username: bk_review73_sources, password: "$source_pw"}
  authorization:
    enabled: true
    authority-public-keys: {auth-rehearsal: $(cat "$w/auth.pub")}
platform-operations:
  review:
    authorization:
      enabled: true
      audience: platform-operations-service
      authority-public-keys: {auth-rehearsal: $(cat "$w/auth.pub")}
    sources:
      listing-base-url: http://127.0.0.1:$listingport
service:
  identity:
    key-id: platform-rehearsal
    private-key-file: $w/platform.pem
a2a:
  auth:
    response-key-id: auth-rehearsal
    response-public-key: $(cat "$w/auth.pub")
  memory:
    key-id: platform-rehearsal
    private-key-file: $w/platform.pem
YML
if [[ "$mode" == --analytics-compat ]]; then
    # 只开启本轮已存在的分析 REST 验签和回环排行 Redis，不配置 Supervisor/Memory 调用。
    cat > "$w/analytics.yml" <<YML
spring:
  data:
    redis:
      host: 127.0.0.1
      port: $redisport
      username: review72-ranking
      password: $ranking_secret
platform-operations:
  analytics:
    authorization:
      enabled: true
      audience: platform-operations-service
      authority-public-keys: {auth-rehearsal: $(cat "$w/auth.pub")}
    ranking:
      use-redis: true
    redis:
      enabled: true
      ranking-key-prefix: "platform-operations:review72:"
      ranking-ttl-hours: 24
YML
fi
cat > "$w/listing.yml" <<YML
listing:
  authorization:
    enabled: true
    audience: listing-master-service
    authority-public-keys: {auth-rehearsal: $(cat "$w/auth.pub")}
  source:
    provider: legacy-local
    dataset-id: legacy-local
  customer-verify:
    key-id: listing-rehearsal
    signing-secret: $(openssl rand -hex 32)
  rag:
    dispatcher-enabled: false
  comparison:
    report:
      storage-dir: $w/reports
service:
  identity:
    key-id: listing-rehearsal
    private-key-file: $w/listing.pem
a2a:
  auth:
    response-key-id: auth-rehearsal
    response-public-key: $(cat "$w/auth.pub")
  memory:
    key-id: listing-rehearsal
    private-key-file: $w/listing.pem
YML
cat > "$w/gateway.yml" <<YML
gateway:
  authorization:
    enabled: true
    key-id: gateway-rehearsal
    private-key-path: $w/gateway.pem
    authority-public-keys: {auth-rehearsal: $(cat "$w/auth.pub")}
    route-audiences:
      auth-service: auth-service
      agent-service: agent-service
      platform-operations-service: platform-operations-service
${interview52_gateway_audience:-}
${studio53_gateway_audiences:-}
  rate-limit:
    enabled: false
spring:
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: auth-service
              uri: http://127.0.0.1:$authport
              predicates: [Path=/auth/**]
            - id: agent-service
              uri: http://127.0.0.1:$agentport
              predicates: [Path=/agent/**]
            - id: platform-operations-service
              uri: http://127.0.0.1:$platformport
              predicates: [Path=/platform-operations/**]
${interview52_gateway_route:-}
${studio53_gateway_routes:-}
dubbo:
  reference:
    com.bkanent.common.rpc.AuthPermissionRpcService:
      url: "dubbo://[::1]:$authrpc/com.bkanent.common.rpc.AuthPermissionRpcService"
    com.bkanent.common.authz.AuthAuthorizationRpcService:
      url: "dubbo://[::1]:$authrpc/com.bkanent.common.authz.AuthAuthorizationRpcService?serialization=fastjson2ctor"
YML

base=(--server.address=127.0.0.1 --server.max-http-request-header-size=64KB --spring.sql.init.mode=never
  --spring.cloud.nacos.config.enabled=false --spring.cloud.nacos.discovery.enabled=false
  --spring.cloud.nacos.config.import-check.enabled=false --spring.cloud.service-registry.auto-registration.enabled=false
  --dubbo.registry.address=N/A --dubbo.consumer.check=false --dubbo.consumer.lazy=true --dubbo.application.qos-enable=false
  --management.endpoint.health.probes.enabled=true --management.health.redis.enabled=false
  --management.health.elasticsearch.enabled=false --management.health.defaults.enabled=false
  --spring.ai.deepseek.api-key=synthetic-loopback --spring.ai.deepseek.base-url=http://127.0.0.1:1
  --rocketmq.name-server=127.0.0.1:1 --spring.elasticsearch.uris=http://127.0.0.1:1)
no_nacos_a2a=--spring.autoconfigure.exclude=com.alibaba.cloud.ai.a2a.autoconfigure.nacos.NacosA2aRegistryAutoConfiguration,com.alibaba.cloud.ai.a2a.autoconfigure.nacos.NacosA2aDiscoveryAutoConfiguration
auth_endpoint=com.bkanent.common.authz.AuthAuthorizationRpcService
principal_endpoint=com.bkanent.common.rpc.AuthPermissionRpcService
unused_memory_endpoint=com.bkanent.common.memory.MemoryV2RpcService
# 首版测试只走本人工作与复盘 REST；懒加载的 Memory V2 不回退其它注册中心或实际服务。
unused_memory_ref="-D$unused_memory_endpoint=dubbo://[::1]:1/$unused_memory_endpoint?group=bkanent-memory&version=2.3.0&serialization=fastjson2ctor&check=false&lazy=true"
beacon_endpoint=com.bkanent.common.rpc.A2aBeaconRpcService
# 复用原生脚本的 Dubbo 直连：Beacon bean 仅解析真实回环 Auth，不接入新的权限或 A2A 调用。
auth_rpc_args=("-D$auth_endpoint=dubbo://[::1]:$authrpc/$auth_endpoint?serialization=fastjson2ctor"
               "-D$principal_endpoint=dubbo://[::1]:$authrpc/$principal_endpoint?serialization=fastjson2ctor"
               "-D$beacon_endpoint=dubbo://[::1]:$authrpc/$beacon_endpoint?serialization=fastjson2ctor")
unused_review_rpcs() {
    local name
    for name in "$@"; do
        name="com.bkanent.common.rpc.$name"
        # 与原生演习一致，未参与本轮的 RPC 固定关闭地址；不能用假成功或服务发现代替。
        printf '%s\n' "-D$name=dubbo://[::1]:1/$name?check=false&lazy=true"
    done
}
mapfile -t agent_unused_rpc_args < <(unused_review_rpcs ListingMasterRpcService ListingBusinessSourceRpcService RagRetrievalRpcService RagSpaceAdminRpcService RagListingDomainRpcService MemoryRagRpcService)
mapfile -t listing_unused_rpc_args < <(unused_review_rpcs RagPrincipalRpcService RagIndexRpcService RagRetrievalRpcService ListingTemporaryAppointmentRpcService ListingViewingAppointmentRpcService CustomerProfileVerifyRpcService ListingSigningIdentityRpcService NotificationRpcService)
boot() {
    local name="$1" project="$2" port="$3" rpc="$4" stage="$5"; shift 5
    local java_args=()
    while [[ "${1:-}" == -D* ]]; do java_args+=("$1"); shift; done
    case "$name" in
        agent|platform|listing)
            if [[ "$name" == agent && "$mode" == --interview-agent-privacy ]]; then
                java_args+=("$uvpc84_memory_ref")
            else
                java_args+=("$unused_memory_ref")
            fi
            set -- "$no_nacos_a2a" "$@"
            ;;
    esac
    "${java_local[@]}" "${java_args[@]}" -jar "$artifact_root/$project/target/$project-1.0.0-SNAPSHOT.jar" \
      "${base[@]}" "--server.port=$port" "--dubbo.protocol.port=$rpc" "--dubbo.application.name=$project" \
      "--spring.application.name=$project" "$@" > "$logs/$name-$stage.log" 2>&1 &
    children["$name"]=$!
}
wait_http() {
    local name="$1" port="$2" path="$3" end=$((SECONDS+180))
    while (( SECONDS < end )); do
        kill -0 "${children[$name]}" 2>/dev/null || { echo "隔离服务退出：$name" >&2; return 1; }
        if curl --noproxy '*' --max-time 2 -fsS "http://127.0.0.1:$port$path" > /dev/null 2>&1; then
            printf 'UREVIEW73_LOCAL_HTTP_READY %s\n' "$name"; return 0
        fi
        sleep 1
    done
    echo "隔离服务未就绪：$name" >&2; return 1
}
wait_auth_rpc() {
    local end=$((SECONDS+60))
    until python3 - "$authrpc" <<'PY'
import socket,sys
with socket.create_connection(("::1", int(sys.argv[1])), 1):
    pass
PY
    do
        kill -0 "${children[auth]}" 2>/dev/null && (( SECONDS < end )) || return 1
        sleep 1
    done
}
stop_one() {
    local name="$1" pid="${children[$1]}" end=$((SECONDS+30))
    kill "$pid" 2>/dev/null || true
    while kill -0 "$pid" 2>/dev/null; do
        (( SECONDS < end )) || return 1
        sleep .2
    done
    wait "$pid" || true
    unset 'children[$name]'
}
boot_platform() {
    local source_mode="$1"; shift
    boot platform platform-operations-service "$platformport" "$platformrpc" "$source_mode" "${auth_rpc_args[@]}" \
      "--spring.config.location=file:$w/platform.yml" "--platform-operations.review.sources.mode=$source_mode" "$@"
    wait_http platform "$platformport" /actuator/health/liveness
}
boot_auth_gateway() {
    local stage="$1" review73_codec_deadline
    # 本机 Auth 的签名与普通 principal RPC 使用同一受控构造器编解码；不改生产协议或任何验证规则。
    boot auth auth-service "$authport" "$authrpc" "$stage" "--spring.profiles.active=local" "--spring.datasource.url=$db" \
      --dubbo.protocol.serialization=fastjson2ctor --dubbo.protocol.prefer-serialization=fastjson2ctor \
      "--spring.config.additional-location=file:$w/auth.yml,file:$w/auth-db.yaml"
    wait_http auth "$authport" /auth/health
    wait_auth_rpc
    # 不是 TCP 探活即算通过。两个正式接口均须由真实 Auth 发布预期编解码。
    for interface in "$auth_endpoint" "$principal_endpoint"; do
        until grep -F "Export dubbo service $interface to url dubbo://[::1]:$authrpc/$interface?" "$logs/auth-$stage.log" \
          | grep -Eq '[?&]prefer.serialization=fastjson2ctor(&|,| )'; do
            [[ -v review73_codec_deadline ]] || review73_codec_deadline=$((SECONDS+25))
            kill -0 "${children[auth]}" 2>/dev/null && (( SECONDS < review73_codec_deadline )) || {
                printf '复盘隔离协议未就绪：%s\n' "$interface" >&2; exit 1;
            }
            sleep 1
        done
    done
    echo 'UREVIEW73_REAL_AUTH_PRINCIPAL_AND_AUTHORIZATION_CODEC_MATCH'
    boot gateway gateway "$gwport" "$gwrpc" "$stage" "${auth_rpc_args[@]}" "--spring.config.location=file:$w/gateway.yml"
    wait_http gateway "$gwport" /auth/health
}
boot_auth_gateway main
if [[ "$mode" == --interview-agent-privacy ]]; then
    uvpc84_run
    exit 0
fi
if [[ "$mode" == --authorization-lifecycle ]]; then
    source "$p/packaged-uvpc111-native.sh"
    uvpc111_run
    exit 0
fi
if [[ "$mode" == --interview-browser-auth ]]; then
    source "$p/packaged-uvpc83-browser.sh"
    uvpc83_browser_run
    exit 0
fi
if [[ "$mode" == --studio-interview-turns ]]; then
    interview52_run
    exit 0
fi
if [[ "$mode" == --studio-protected-assets ]]; then
    studio53_run
    exit 0
fi

if [[ "$mode" == --analytics-compat ]]; then
    record_analytics_facts() {
        local table
        for table in employee_kpi_stat employee_daily_workload listing_turnover_stat store_dashboard_snapshot; do
            sale_mysql_root bk_platform_operations -e "SELECT * FROM $table ORDER BY id" || return
        done
    }
    cold_facts="$(record_analytics_facts | sha256sum)"
    boot_platform fixture "--spring.config.additional-location=file:$w/analytics.yml"
    python3 "$p/store-review72-analytics-gateway.py" --gateway-port "$gwport" --redis-port "$redisport" \
      --auth-secret-file "$w/review73-pass" --ranking-secret-file "$w/review72-ranking-pass" \
      --callback-result "$analytics_callbacks" | tee "$logs/analytics-compat.log"
    [[ "$(record_analytics_facts | sha256sum)" == "$cold_facts" ]]
    [[ "$(sale_mysql_root bk_platform_operations -e 'SELECT COUNT(*) FROM store_review_matter WHERE data_mode="SIMULATED"')" == 1 ]]
    [[ "$(sale_mysql_root bk_platform_operations -e 'SELECT COUNT(*) FROM store_review_action')" == 1 ]]
    [[ "$(sale_mysql_root bk_platform_operations -e 'SELECT COUNT(*) FROM store_review_action_receipt')" == 1 ]]
    echo 'UREVIEW72_REVIEW_AND_ANALYTICS_MYSQL_FACTS_UNCHANGED'
    printf 'UREVIEW72_CAPTURED_EXACT_TEST_MODE %s\n' "$mode"
    exit 0
fi


if [[ "$mode" == --studio-entry-identity ]]; then
    # 仅本轮全新回环实例的合成挂牌；拒绝路径使用同一真实 ON_SALE 行和另一位用户。
    [[ "$(sale_mysql_root bk_listing -e "SELECT CONCAT_WS(':',@@bind_address,COUNT(*))
       FROM listing_info WHERE id IN (87007311,87007312)")" == '127.0.0.1:0' ]]
    sale_mysql_root bk_listing <<'SQL'
INSERT INTO listing_info(id,broker_id,owner_user_id,title,address,layout,area,total_price,status,version)
VALUES
 (87007311,87007301,87007301,'STUDIO13_SYNTHETIC_A','合成地址甲','2室',80,100,'ON_SALE',1),
 (87007312,87007301,87007301,'STUDIO13_SYNTHETIC_B','合成地址乙','3室',96,120,'ON_SALE',2);
SQL
    listing_before="$(sale_mysql_root bk_listing -e       'SELECT * FROM listing_info WHERE id IN (87007311,87007312) ORDER BY id' | sha256sum)"
    studio_signing_secret="$(openssl rand -hex 40)"
    cat > "$w/studio13-agent.yml" <<YML
agent:
  rag-consumer:
    versioned-authorization-required: true
    key-id: studio13-agent
    signing-secret: "$studio_signing_secret"
YML
    cat > "$w/studio13-listing.yml" <<YML
listing:
  rag:
    versioned-authorization-required: true
    trusted-callers:
      studio13-agent:
        caller-service: agent-service
        secret: "$studio_signing_secret"
YML
    boot listing listing-master-service "$listingport" "$listingrpc" studio13 "${auth_rpc_args[@]}" "${listing_unused_rpc_args[@]}"       "--spring.config.location=file:$w/listing.yml,file:$w/listing-db.yaml,file:$w/studio13-listing.yml"       "--spring.datasource.url=$listingdb"
    wait_http listing "$listingport" /listings/health
    studio_listing_interface=com.bkanent.common.rpc.ListingBusinessSourceRpcService
    studio_export_deadline=$((SECONDS+45))
    until grep -Fq "Export dubbo service $studio_listing_interface to url dubbo://[::1]:$listingrpc/$studio_listing_interface?" "$logs/listing-studio13.log"; do
        kill -0 "${children[listing]}" 2>/dev/null && (( SECONDS < studio_export_deadline )) || exit 1
        sleep 1
    done
    boot_platform fixture
    curl --noproxy '*' --max-time 5 -fsS "http://127.0.0.1:$platformport/.well-known/agent.json"       | python3 -c 'import json,sys; assert json.load(sys.stdin)["name"]=="platform-operations-agent"'
    mapfile -t studio_unused < <(unused_review_rpcs ListingMasterRpcService RagRetrievalRpcService RagSpaceAdminRpcService RagListingDomainRpcService MemoryRagRpcService)
    boot agent agent-service "$agentport" "$agentrpc" studio13 "${auth_rpc_args[@]}" "${studio_unused[@]}"       "-D$studio_listing_interface=dubbo://[::1]:$listingrpc/$studio_listing_interface?serialization=fastjson2ctor"       "--spring.datasource.url=$agentdb" "--spring.config.location=file:$w/agent.yml,file:$w/agent-db.yaml,file:$w/studio13-agent.yml"
    wait_http agent "$agentport" /agent/health
    python3 "$p/store-review73-signed-gateway.py" "$w/review73-pass" --gateway-port "$gwport"       --mode studio-entry-identity | tee "$logs/studio13-signed.log"
    [[ "$(sale_mysql_root bk_agent -e "SELECT CONCAT_WS(':',
       (SELECT COUNT(*) FROM studio_work WHERE owner_id IN ('87007301','87007302')),
       (SELECT COUNT(*) FROM studio_work WHERE owner_id='87007301' AND context_revision=1 AND ui_revision=1),
       (SELECT COUNT(*) FROM studio_command WHERE owner_id='87007301' AND kind IN ('LOAD_CONTEXT_LISTINGS','COMPARE_LISTINGS') AND status='COMPLETED'),
       (SELECT COUNT(*) FROM studio_command),
       (SELECT COUNT(*) FROM studio_artifact_series WHERE owner_id='87007301' AND current_version=1),
       (SELECT COUNT(*) FROM studio_artifact_revision),
       (SELECT COUNT(*) FROM studio_run),(SELECT COUNT(*) FROM studio_message))")" == '2:1:2:2:2:2:0:0' ]]
    [[ "$(sale_mysql_root bk_listing -e       'SELECT * FROM listing_info WHERE id IN (87007311,87007312) ORDER BY id' | sha256sum)" == "$listing_before" ]]
    echo 'STUDIO13_NATIVE_TWO_OWNER_READ_RECEIPTS_ZERO_UNAUTHORIZED_WRITES_AND_ORIGINAL_LISTINGS_UNCHANGED_OK'
    if [[ "${BK_STUDIO54_REVIEW_PAGINATION_NATIVE:-0}" == 1 ]]; then
        python3 "$p/store-review73-signed-gateway.py" "$w/review73-pass" --gateway-port "$gwport" \
          --mode studio54-review-pagination | tee "$logs/studio54-review.log"
        [[ "$(sale_mysql_root bk_platform_operations -e "SELECT CONCAT_WS(':',
           (SELECT COUNT(*) FROM store_review_matter WHERE data_mode='SIMULATED'),
           (SELECT COUNT(*) FROM store_review_action),(SELECT COUNT(*) FROM store_review_action_receipt))")" == '2:0:0' ]]
        echo 'STUDIO54_NATIVE_PHYSICAL_SIMULATED_REVIEW_ROWS_ZERO_ACTIONS_OK'
    fi
    exit 0
fi

probe() {
    python3 "$p/store-review73-signed-gateway.py" "$w/review73-pass" --gateway-port "$gwport" --mode "$1"
}
if [[ "$mode" != --http-source-denied ]]; then
    boot_platform fixture
    curl --noproxy '*' --max-time 5 -fsS "http://127.0.0.1:$platformport/.well-known/agent.json" \
      | python3 -c 'import json,sys; assert json.load(sys.stdin)["name"]=="platform-operations-agent"'
    boot agent agent-service "$agentport" "$agentrpc" main "${auth_rpc_args[@]}" "${agent_unused_rpc_args[@]}" "--spring.datasource.url=$agentdb" \
      "--spring.config.location=file:$w/agent.yml,file:$w/agent-db.yaml"
    wait_http agent "$agentport" /agent/health
    probe simulated | tee "$logs/simulated-signed.log"
    node_bin="$(command -v node)"
    (cd "$front"; exec env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 VITE_DEV_PROXY_TARGET="http://127.0.0.1:$gwport" \
      "$node_bin" ./node_modules/vite/bin/vite.js --host 127.0.0.1 --port "$viteport" --strictPort) > "$logs/vite.log" 2>&1 &
    children[vite]=$!
    wait_http vite "$viteport" /business
    (cd "$front"; env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 BK_REVIEW73_ISOLATED_NATIVE=1 \
      BK_REVIEW73_SYNTHETIC_PASSWORD_FILE="$w/review73-pass" STUDIO_TEST_ORIGIN="http://127.0.0.1:$viteport" \
      PLAYWRIGHT_MODULE="$PLAYWRIGHT_MODULE" CHROMIUM_BIN="$CHROMIUM_BIN" "$node_bin" tests/store-review-73-signed-gateway.browser.mjs) \
      | tee "$logs/simulated-browser.log"
    [[ "$(sale_mysql_root bk_platform_operations -e 'SELECT COUNT(*) FROM store_review_matter WHERE data_mode="SIMULATED"')" == 2 ]]
    [[ "$(sale_mysql_root bk_platform_operations -e 'SELECT COUNT(*) FROM store_review_action')" == 3 ]]
    [[ "$(sale_mysql_root bk_platform_operations -e 'SELECT COUNT(*) FROM store_review_action_receipt')" == 3 ]]
    stop_one vite
    stop_one agent
    stop_one platform
fi

if [[ "$mode" != --simulated ]]; then
    before="$(sale_mysql_root bk_platform_operations -e 'SELECT COUNT(*) FROM store_review_matter')"
    boot listing listing-master-service "$listingport" "$listingrpc" negative "${auth_rpc_args[@]}" "${listing_unused_rpc_args[@]}" \
      "--spring.config.location=file:$w/listing.yml,file:$w/listing-db.yaml" "--spring.datasource.url=$listingdb" \
      --server.tomcat.accesslog.enabled=true "--server.tomcat.accesslog.directory=$logs" \
      --server.tomcat.accesslog.prefix=listing-review-source --server.tomcat.accesslog.suffix=.log \
      --server.tomcat.accesslog.file-date-format= '--server.tomcat.accesslog.pattern=%m %U %s' --server.tomcat.accesslog.buffered=false
    wait_http listing "$listingport" /listings/health
    boot_platform http
    probe http-source-denied | tee "$logs/true-listing-negative.log"
    grep -Eq '^POST /listings/business/v1/search (401|403)$' "$logs/listing-review-source.log"
    [[ "$(sale_mysql_root bk_platform_operations -e 'SELECT COUNT(*) FROM store_review_matter')" == "$before" ]]
fi
printf 'UREVIEW73_CAPTURED_EXACT_TEST_MODES %s\n' "$mode"
