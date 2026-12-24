# 仅验已确认的正常真实 Agent→Interview→Memory 路径；真实调用身份与领域授权不变。
uvpc84_prepare() {
    [[ "$mode" == --interview-agent-privacy && "${BK_UVPC84_INTERVIEW_AGENT_NATIVE:-0}" == 1 ]]
    local key
    for key in interview memory; do
      openssl genpkey -algorithm ED25519 -out "$w/$key.pem"
      openssl pkey -in "$w/$key.pem" -pubout -outform DER | base64 -w0 > "$w/$key.pub"
    done
    local memory_secret principal_secret memory_pw agent_pw
    memory_secret="$(openssl rand -hex 32)"; principal_secret="$(openssl rand -hex 32)"
    memory_pw="$(openssl rand -hex 32)"; agent_pw="$(openssl rand -hex 32)"
    # 既有Nacos精确允许的合成管理人操作，未给角色追加实际权限。
    uvpc84_auth_acl='        permission-codes: [business.review.create.store, business.review.observation.read.store, business.review.plan.confirm.store, business.review.plan.write.store, business.review.read.store, interview.assist]'
    uvpc84_auth_memory="  rag:
    rpc:
      trusted-keys:
        memory-local:
          caller-service: memory-service
          secret: $memory_secret
      response-key-id: principal-local
      response-secret: $principal_secret"
    # 仅因现行 Memory session-owner HTTP 仍使用原 principal RPC；不启动RAG、不扩其查询权限。
    uvpc84_memory_ref="-Dcom.bkanent.common.memory.MemoryV2RpcService=dubbo://[::1]:$listingrpc/com.bkanent.common.memory.MemoryV2RpcService?serialization=fastjson2ctor&group=bkanent-memory&version=2.3.0"
    sale_mysql_root <<SQL
CREATE USER 'bk_uvpc84_memory'@'127.0.0.1' IDENTIFIED BY '$memory_pw';
CREATE USER 'bk_uvpc84_agent'@'127.0.0.1' IDENTIFIED BY '$agent_pw';
GRANT SELECT,INSERT,UPDATE,DELETE ON bk_memory.* TO 'bk_uvpc84_memory'@'127.0.0.1';
GRANT SELECT,INSERT,UPDATE,DELETE ON bk_agent.* TO 'bk_uvpc84_agent'@'127.0.0.1';
SQL
    cat > "$w/uvpc84-memory.yml" <<YML
spring:
  datasource:
    username: bk_uvpc84_memory
    password: $memory_pw
    driver-class-name: com.mysql.cj.jdbc.Driver
    url: "jdbc:mysql://127.0.0.1:$mysql_port/bk_memory?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
memory:
  v2:
    authorization-context-enabled: true
    authz-authority-public-keys: {auth-rehearsal: $(cat "$w/auth.pub")}
    trusted-callers:
      agent-service:
        public-keys: {agent-rehearsal: $(cat "$w/agent.pub")}
        service-delivery: true
        allowed-agents-by-domain: {supervisor: [supervisor-agent]}
      interview-service:
        public-keys: {interview-rehearsal: $(cat "$w/interview.pub")}
        service-delivery: true
        allowed-agents-by-domain: {interview: [interview-agent]}
  system-constraint-bootstrap:
    enabled: false
  rag:
    versioned-authorization-required: true
    key-id: memory-local
    signing-secret: $memory_secret
    auth-key-id: principal-local
    auth-signing-secret: $principal_secret
service:
  identity:
    key-id: memory-rehearsal
    private-key-file: $w/memory.pem
a2a:
  memory:
    key-id: memory-rehearsal
    private-key-file: $w/memory.pem
YML
    cat > "$w/uvpc84-agent-db.yml" <<YML
spring:
  datasource:
    username: bk_uvpc84_agent
    password: $agent_pw
    driver-class-name: com.mysql.cj.jdbc.Driver
    url: "jdbc:mysql://127.0.0.1:$mysql_port/bk_agent?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
YML
}
uvpc84_run() {
    local -a base_new=() unused=()
    local flag
    for flag in "${base[@]}"; do
      if [[ "$flag" == --spring.ai.deepseek.base-url=* ]]; then base_new+=("--spring.ai.deepseek.base-url=http://127.0.0.1:$viteport")
      else base_new+=("$flag"); fi
    done
    local -a base=("${base_new[@]}")
    python3 "$p/packaged-uvpc84-model.py" "$w" "$viteport" >"$logs/uvpc84-model.log" 2>&1 &
    children[uvpc84model]=$!
    wait_http uvpc84model "$viteport" /fixture-ready
    mapfile -t unused < <(unused_review_rpcs RagIndexRpcService RagRetrievalRpcService MemoryRagRetrievalRpcService)
    boot memory memory-service "$listingport" "$listingrpc" uvpc84 "${auth_rpc_args[@]}" "${unused[@]}" \
      "-Dcom.bkanent.common.rpc.RagPrincipalRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.rpc.RagPrincipalRpcService?serialization=fastjson2ctor" \
      --dubbo.protocol.serialization=fastjson2ctor --dubbo.protocol.prefer-serialization=fastjson2ctor \
      "--spring.config.location=file:$w/uvpc84-memory.yml"
    wait_http memory "$listingport" /actuator/health/liveness
    boot interview interview-service "$platformport" "$platformrpc" uvpc84 "${auth_rpc_args[@]}" "$uvpc84_memory_ref" "$no_nacos_a2a" \
      "--spring.config.location=file:$w/interview52.yml" --spring.ai.model.chat=deepseek \
      --spring.ai.alibaba.a2a.server.enabled=true --spring.ai.alibaba.a2a.server.message-url=/a2a \
      --spring.ai.alibaba.a2a.server.card.name=interview-agent "--spring.ai.alibaba.a2a.server.card.url=http://127.0.0.1:$platformport/a2a" \
      --spring.ai.alibaba.a2a.server.card.capabilities.streaming=true \
      --agent.a2a.authorization.enabled=true "--agent.a2a.authorization.authority-public-keys.auth-rehearsal=$(cat "$w/auth.pub")" \
      "--agent.a2a.authorization.trusted-caller-public-keys.agent-rehearsal=$(cat "$w/agent.pub")" \
      --service.identity.key-id=interview-rehearsal "--service.identity.private-key-file=$w/interview.pem" \
      --a2a.memory.key-id=interview-rehearsal "--a2a.memory.private-key-file=$w/interview.pem"
    wait_http interview "$platformport" /actuator/health/liveness
    curl --noproxy '*' --max-time 5 -fsS "http://127.0.0.1:$platformport/.well-known/agent.json" \
      | python3 -c 'import json,sys; x=json.load(sys.stdin); assert x["name"]=="interview-agent" and x["capabilities"]["streaming"] is True'
    python3 "$p/packaged-studio52-native.py" agent-privacy-seed "$w" "$gwport" "$viteport" | tee "$logs/uvpc84-seed.log"
    local tickets_before
    tickets_before="$(sale_mysql_root bk_interview -e 'SELECT COUNT(*) FROM interview_participant_ticket')"
    # 仅替换本轮封闭隔离配置中的占位目标，注册真实现行Interview而非伪造目录/新增授权。
    python3 - "$w/agent.yml" "$w/uvpc84-agent.yml" "$listingport" <<'PY'
from pathlib import Path
import sys
a=Path(sys.argv[1]).read_text()
assert a.count("platform-operations-agent")==3 and "supported-domains: [platform-operations]" in a
a=a.replace("platform-operations-agent","interview-agent").replace("platform-operations-service","interview-service").replace("supported-domains: [platform-operations]","supported-domains: [interview]")
a=a.replace("base-url: http://127.0.0.1:1","base-url: http://127.0.0.1:"+sys.argv[3])
a=a.replace("discovery-enabled: false","discovery-enabled: true").replace("strict-nacos: false","strict-nacos: false")
a=a.replace("    audience: agent-service\n","    audience: agent-service\n    baseline-capabilities: [\"a2a:interview-agent\"]\n")
Path(sys.argv[2]).write_text(a)
PY
    boot agent agent-service "$agentport" "$agentrpc" uvpc84 "${auth_rpc_args[@]}" "${agent_unused_rpc_args[@]}" \
      "--spring.config.location=file:$w/uvpc84-agent.yml,file:$w/uvpc84-agent-db.yml" --spring.ai.model.chat=deepseek
    wait_http agent "$agentport" /agent/health
    # 静态健康可早于应用启动完成；等待原Spring readiness，避免在首次真实绑定前与启动争抢。
    wait_http agent "$agentport" /actuator/health/readiness
    echo UVPC84_NATIVE_AGENT_APPLICATION_READY_BEFORE_OWNER_REQUEST
    python3 "$p/packaged-uvpc84-proof.py" "$w" "$gwport" | tee "$logs/uvpc84-proof.log"
    # 验本域正常开台、不新签发票、两层实际归档、实际原进度及终态，不输出数据库正文。
    # 逐项只输出固定核验标签；既不输出查到的值或原SQL，也不折算失败。
    uvpc84_assert() {
        local label="$1" expected="$2" database="$3" statement="$4" actual
        if ! actual="$(sale_mysql_root "$database" -e "$statement" 2>/dev/null)"; then
            printf 'UVPC84_PHYSICAL_%s_QUERY_FAILED\n' "$label"
            return 1
        fi
        if [[ "$actual" != "$expected" ]]; then
            printf 'UVPC84_PHYSICAL_%s_NOT_PROVEN\n' "$label"
            return 1
        fi
        printf 'UVPC84_PHYSICAL_%s_OK\n' "$label"
    }
    uvpc84_assert TICKET_COUNT_UNCHANGED "$tickets_before" bk_interview 'SELECT COUNT(*) FROM interview_participant_ticket'
    uvpc84_assert ORIGINAL_SESSION_OWNER_AND_STATE 1:1:1 bk_interview 'SELECT CONCAT_WS(":",COUNT(*),SUM(status="IN_PROGRESS"),SUM(created_by_user_id=87007301)) FROM interview_session'
    uvpc84_assert MEMORY_BOTH_DOMAINS 2 bk_memory "SELECT COUNT(DISTINCT domain_id) FROM memory_conversation c JOIN memory_message m ON m.context_id=c.context_id WHERE owner_id='87007301' AND domain_id IN ('supervisor','interview') AND m.state='ACTIVE'"
    uvpc84_assert MEMORY_ORIGINAL_TOOL 1 bk_memory "SELECT COUNT(*)>0 FROM memory_conversation c JOIN memory_message m ON m.context_id=c.context_id WHERE c.owner_id='87007301' AND c.domain_id='interview' AND c.agent_id='interview-agent' AND JSON_UNQUOTE(JSON_EXTRACT(m.payload_json,'$.role'))='TOOL' AND m.payload_json LIKE '%startInterviewSession%' AND m.payload_json LIKE '%entryPath%'"
    uvpc84_assert MEMORY_PRIVATE_VALUE_ABSENT 0 bk_memory "SELECT COUNT(*) FROM memory_message WHERE payload_json LIKE '%synthetic-loopback%'"
    # 真实访谈流要显示固定阶段和终态，不能把子模型原片段当 progress artifact；其他 Agent 不作此断言。
    # 只记录本轮固定事件类别、来源的数量，发生失败仍保留精确原断言。
    local label event_count
    for label in agent.started agent.progress agent.delta agent.completed; do
        event_count="$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_event_audit WHERE session_id='uvpc84-session' AND agent_id='interview-agent' AND event_type='$label'" 2>/dev/null)"
        [[ "$event_count" =~ ^[0-9]+$ ]]
        printf 'UVPC84_SAFE_EVENT_COUNT %s %s\n' "$label" "$event_count"
    done
    for label in a2a.status a2a.task a2a.artifact; do
        event_count="$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_event_audit WHERE session_id='uvpc84-session' AND agent_id='interview-agent' AND JSON_UNQUOTE(JSON_EXTRACT(metadata_json,'$.source'))='$label'" 2>/dev/null)"
        [[ "$event_count" =~ ^[0-9]+$ ]]
        printf 'UVPC84_SAFE_SOURCE_COUNT %s %s\n' "$label" "$event_count"
    done
    uvpc84_assert FIXED_INTERVIEW_STAGE 1 bk_agent "SELECT COUNT(*)>0 FROM agent_event_audit WHERE session_id='uvpc84-session' AND agent_id='interview-agent' AND event_type='agent.progress' AND content='访谈处理中'"
    uvpc84_assert INTERVIEW_TERMINAL 1 bk_agent "SELECT COUNT(*)>0 FROM agent_event_audit WHERE session_id='uvpc84-session' AND agent_id='interview-agent' AND event_type='agent.delta' AND content LIKE '%实际访谈入口已核实%'"
    uvpc84_assert INTERVIEW_NO_PROGRESS_ARTIFACT 0 bk_agent "SELECT COUNT(*) FROM agent_event_audit WHERE session_id='uvpc84-session' AND agent_id='interview-agent' AND (artifact_id LIKE '%:progress:%' OR metadata_json LIKE '%:progress:%')"
    echo UVPC84_NATIVE_REAL_INTERVIEW_FIXED_STAGE_AND_TERMINAL_NO_MODEL_PROGRESS_OK
    uvpc84_assert EVENT_PRIVATE_VALUE_ABSENT 0 bk_agent "SELECT COUNT(*) FROM agent_event_audit WHERE session_id='uvpc84-session' AND CONCAT_WS(' ',content,metadata_json) LIKE '%synthetic-loopback%'"
    # RemoteTaskArtifactStore 为现行主实现；Memory 既有 owner 入口返回的原产物ID必须与真账源精确一致。
    local artifact_id artifact_source artifact_version interview_id
    read -r artifact_id artifact_source artifact_version interview_id < <(python3 -c 'import json,sys; x=json.load(open(sys.argv[1])); print(x["artifactId"],x["sourceArtifactId"],x["versionNo"],x["interviewId"])' "$w/uvpc84-artifact-witness.json")
    [[ "$artifact_id" =~ ^[0-9a-f-]{36}$ && "$artifact_source" =~ ^[A-Za-z0-9._:-]{1,255}$ && "$artifact_version" == 1 && "$interview_id" =~ ^[1-9][0-9]*$ ]]
    uvpc84_assert ORIGINAL_ARTIFACT 1 bk_memory "SELECT COUNT(*) FROM task_artifact_memory a JOIN session_shared_memory s ON s.session_id=a.session_id
        WHERE a.artifact_id='$artifact_id' AND a.task_id='uvpc84-run' AND a.session_id='uvpc84-session' AND s.user_id='87007301'
          AND a.agent_id='interview-agent' AND a.artifact_type='interview.entry-ref' AND a.version_no=$artifact_version AND a.deleted=0 AND s.deleted=0
          AND JSON_UNQUOTE(JSON_EXTRACT(a.content_json,'$.entryPath'))='/interviews/$interview_id'
          AND JSON_UNQUOTE(JSON_EXTRACT(a.content_json,'$.sessionId'))='$interview_id'
          AND JSON_UNQUOTE(JSON_EXTRACT(a.content_json,'$.status'))='IN_PROGRESS'
          AND JSON_UNQUOTE(JSON_EXTRACT(a.metadata_json,'$.sourceArtifactId'))='$artifact_source'"
    uvpc84_assert ORIGINAL_ARTIFACT_UNIQUE 1 bk_memory "SELECT COUNT(*) FROM task_artifact_memory WHERE task_id='uvpc84-run' AND session_id='uvpc84-session' AND agent_id='interview-agent' AND artifact_type='interview.entry-ref' AND deleted=0"
    uvpc84_assert ARTIFACT_PRIVATE_VALUE_ABSENT 0 bk_memory "SELECT COUNT(*) FROM task_artifact_memory WHERE session_id='uvpc84-session' AND CONCAT_WS(' ',content_json,metadata_json) LIKE '%synthetic-loopback%'"
    uvpc84_assert HISTORICAL_LOCAL_ARTIFACT_UNUSED 0 bk_agent "SELECT COUNT(*) FROM agent_task_artifact WHERE session_id='uvpc84-session'"
    echo UVPC84_NATIVE_REAL_TOOL_MODEL_MEMORY_AND_ARTIFACT_PHYSICAL_SAFE_NORMAL_PATH_OK
}
