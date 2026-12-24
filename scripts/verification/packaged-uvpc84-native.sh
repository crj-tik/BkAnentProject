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
    if [[ "${BK_UVPC114_NATIVE:-0}" == 1 ]]; then
      # 仅为新建独占合成发起人配置既有活跃资料提交及报告生成权限；其他用户/角色及权限目录不变。
      sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role(id,role_code,role_name) VALUES (87007325,'PILOT_UVPC114_REPORT','隔离访谈报告');
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 87007325,permission_code FROM auth_permission WHERE permission_code IN ('interview.asset.submit','interview.report.generate') AND active=1;
INSERT INTO auth_user_role(user_id,role_id) VALUES (87007301,87007325);
SQL
      [[ "$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(permission_code ORDER BY permission_code) FROM auth_role_permission WHERE role_id=87007325")" == 'interview.asset.submit,interview.report.generate' ]]
      [[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT_WS(':',COUNT(*),SUM(user_id=87007301)) FROM auth_user_role WHERE role_id=87007325")" == '1:1' ]]
      uvpc84_auth_acl="${uvpc84_auth_acl%]}, interview.asset.submit, interview.report.generate]"
    fi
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
uvpc84_boot_memory_interview() {
    boot memory memory-service "$listingport" "$listingrpc" "$uvpc84_stage" "${auth_rpc_args[@]}" "${unused[@]}" \
      "-Dcom.bkanent.common.rpc.RagPrincipalRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.rpc.RagPrincipalRpcService?serialization=fastjson2ctor" \
      --dubbo.protocol.serialization=fastjson2ctor --dubbo.protocol.prefer-serialization=fastjson2ctor \
      "--spring.config.location=file:$w/uvpc84-memory.yml"
    wait_http memory "$listingport" /actuator/health/liveness
    local -a uvpc114_guard_debug=()
    if [[ "${BK_UVPC114_CONTROL_NATIVE:-0}" == 1 ]]; then
      uvpc114_guard_debug+=(--logging.level.com.bkanent.common.a2a.A2aAuthenticatedRequestGuard=DEBUG)
    fi
    boot interview interview-service "$platformport" "$platformrpc" "$uvpc84_stage" "${auth_rpc_args[@]}" "$uvpc84_memory_ref" "$no_nacos_a2a" "${uvpc114_guard_debug[@]}" \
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
}
uvpc84_boot_agent() {
    local -a uvpc114_agent_debug=()
    [[ "${BK_UVPC114_CONTROL_NATIVE:-0}" != 1 ]] || uvpc114_agent_debug+=(--logging.level.com.bkanent.agent.controller.AgentController=DEBUG)
    boot agent agent-service "$agentport" "$agentrpc" "$uvpc84_stage" "${auth_rpc_args[@]}" "${agent_unused_rpc_args[@]}" \
      "--spring.config.location=file:$w/uvpc84-agent.yml,file:$w/uvpc84-agent-db.yml" --spring.ai.model.chat=deepseek "${uvpc114_agent_debug[@]}"
    wait_http agent "$agentport" /agent/health
    # 静态健康可早于应用启动完成；等待原Spring readiness，避免在首次真实绑定前与启动争抢。
    wait_http agent "$agentport" /actuator/health/readiness
    echo UVPC84_NATIVE_AGENT_APPLICATION_READY_BEFORE_OWNER_REQUEST
}
uvpc84_run() {
    local uvpc84_stage=uvpc84
    local -a base_new=() unused=()
    local flag
    for flag in "${base[@]}"; do
      if [[ "$flag" == --spring.ai.deepseek.base-url=* ]]; then base_new+=("--spring.ai.deepseek.base-url=http://127.0.0.1:$viteport")
      else base_new+=("$flag"); fi
    done
    local -a base=("${base_new[@]}")
    local fixture_model=packaged-uvpc84-model.py
    [[ "${BK_UVPC114_NATIVE:-0}" != 1 ]] || fixture_model=packaged-uvpc114-report-model.py
    python3 "$p/$fixture_model" "$w" "$viteport" >"$logs/uvpc84-model.log" 2>&1 &
    children[uvpc84model]=$!
    wait_http uvpc84model "$viteport" /fixture-ready
    mapfile -t unused < <(unused_review_rpcs RagIndexRpcService RagRetrievalRpcService MemoryRagRetrievalRpcService)
    uvpc84_boot_memory_interview
    python3 "$p/packaged-studio52-native.py" agent-privacy-seed "$w" "$gwport" "$viteport" | tee "$logs/uvpc84-seed.log"
    local tickets_before
    tickets_before="$(sale_mysql_root bk_interview -e 'SELECT COUNT(*) FROM interview_participant_ticket')"
    # 仅替换本轮封闭隔离配置中的占位目标，注册真实现行Interview而非伪造目录/新增授权。
    python3 - "$w/agent.yml" "$w/uvpc84-agent.yml" "$listingport" "${BK_UVPC114_NATIVE:-0}" <<'PY'
from pathlib import Path
import sys
a=Path(sys.argv[1]).read_text()
assert a.count("platform-operations-agent")==3 and "supported-domains: [platform-operations]" in a
a=a.replace("platform-operations-agent","interview-agent").replace("platform-operations-service","interview-service").replace("supported-domains: [platform-operations]","supported-domains: [interview]")
a=a.replace("base-url: http://127.0.0.1:1","base-url: http://127.0.0.1:"+sys.argv[3])
a=a.replace("discovery-enabled: false","discovery-enabled: true").replace("strict-nacos: false","strict-nacos: false")
a=a.replace("    audience: agent-service\n","    audience: agent-service\n    baseline-capabilities: [\"a2a:interview-agent\"]\n")
if sys.argv[4]=="1":
    # 官方 Interview 已登记支持异步；当前 HTTP Card 不含专用扩展，用真实支持的本地注册属性，不伪造返回。
    a=a.replace("        supported-domains: [interview]\n","        supported-domains: [interview]\n        supports-async-task: true\n")
Path(sys.argv[2]).write_text(a)
PY
    uvpc84_boot_agent
    if [[ "${BK_UVPC114_NATIVE:-0}" == 1 ]]; then
        python3 "$p/packaged-studio52-native.py" uvpc114-report "$w" "$gwport" "$viteport" | tee "$logs/uvpc114-report.log"
        # 实际领域报告账源只验证本轮原材料及原请求关联，不导出正文。
        local cid aid rid report_id
        read -r cid aid rid report_id < <(python3 -c 'import json,sys; a=json.load(open(sys.argv[1])); print(a["caseId"],a["assetId"],a["reportTaskId"],a["reportId"])' "$w/uvpc114-report-receipt.json")
        for n in "$cid" "$aid" "$rid" "$report_id"; do [[ "$n" =~ ^[1-9][0-9]*$ ]]; done
        [[ "$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',(SELECT COUNT(*) FROM interview_asset),(SELECT COUNT(*) FROM interview_report_task),(SELECT COUNT(*) FROM interview_report))")" == '1:1:1' ]] || { echo UVPC114_PHYSICAL_SINGLE_SOURCE_TASK_REPORT_NOT_PROVEN; return 1; }
        [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_report_task t JOIN interview_report r ON r.task_id=t.id JOIN interview_asset a ON a.id=t.asset_id JOIN interview_session s ON s.case_id=a.case_id
          WHERE t.id=$rid AND r.id=$report_id AND t.report_id=r.id AND t.case_id=$cid AND r.case_id=$cid AND r.asset_id=$aid AND a.id=$aid
          AND a.case_id=$cid AND a.source='UPLOAD' AND a.visibility='PRIVATE' AND a.deleted=0 AND a.content_hash=SHA2(a.content,256)
          AND t.status='SUCCEEDED' AND t.requested_by_user_id=87007301 AND s.created_by_user_id=87007301
          AND t.source_content_hash=a.content_hash AND r.source_content_hash=a.content_hash
          AND t.source_revision=a.content_revision AND r.source_revision=a.content_revision
          AND t.source_sanitization_revision=a.sanitization_revision AND t.template_version=r.template_version
          AND t.input_snapshot_hash=r.input_snapshot_hash AND t.lease_epoch>0 AND t.lease_owner IS NULL AND t.lease_expires_at IS NULL")" == 1 ]] || { echo UVPC114_PHYSICAL_EXACT_REPORT_SOURCE_OWNER_AND_EPOCH_NOT_PROVEN; return 1; }
        echo UVPC114_PHYSICAL_EXACT_PRIVATE_SOURCE_OWNER_ONE_TASK_ONE_REPORT_OK
        # async.accepted 只能来自程序正式 submitAsync；async.completed 只能来自其实际 getTask 的原远端结果。
        for n in 1 2; do
          local scene="uvpc114-scene-$n" run="uvpc114-report-$n"
          local event_counts owner_lengths
          event_counts="$(sale_mysql_root bk_agent -e "SELECT CONCAT_WS(':',COALESCE(SUM(event_type='a2a.async.accepted'),0),COALESCE(SUM(event_type='a2a.async.completed'),0),COALESCE(SUM(event_type='agent.completed'),0),COALESCE(MAX(CHAR_LENGTH(async_task_id)),0)) FROM agent_event_audit WHERE session_id='$scene' AND agent_id='interview-agent'")"
          owner_lengths="$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',COUNT(*),COALESCE(MIN(CHAR_LENGTH(task_id)),0),COALESCE(MAX(CHAR_LENGTH(task_id)),0),COALESCE(SUM(session_id='$scene' AND context_id='$scene' AND caller_service='agent-service'),0)) FROM a2a_task_owner WHERE actor_id=87007301 AND run_id='$run'")"
          [[ "$event_counts" =~ ^[0-9]+:[0-9]+:[0-9]+:[0-9]+$ && "$owner_lengths" =~ ^[0-9]+:[0-9]+:[0-9]+:[0-9]+$ ]]
          printf 'UVPC114_SAFE_REAL_ASYNC_EVENT_COUNTS_AND_ID_LENGTH round=%s accepted:completed:terminal:max_length=%s owner_count:min_length:max_length:scope_match=%s\n' "$n" "$event_counts" "$owner_lengths"
          [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_event_audit a JOIN agent_event_audit b
            ON a.session_id=b.session_id AND a.task_id=b.task_id AND a.agent_id=b.agent_id
              AND a.async_task_id=b.async_task_id AND a.async_task_id=a.task_id
              AND a.async_task_id=JSON_UNQUOTE(JSON_EXTRACT(a.metadata_json,'$.asyncTaskId'))
              AND b.async_task_id=JSON_UNQUOTE(JSON_EXTRACT(b.metadata_json,'$.asyncTaskId'))
            JOIN bk_interview.a2a_task_owner o ON o.task_id=JSON_UNQUOTE(JSON_EXTRACT(a.metadata_json,'$.asyncTaskId'))
            WHERE a.session_id='$scene' AND a.agent_id='interview-agent' AND a.event_type='a2a.async.accepted'
              AND b.event_type='a2a.async.completed' AND JSON_UNQUOTE(JSON_EXTRACT(b.metadata_json,'$.status'))='COMPLETED'
              AND CAST(JSON_UNQUOTE(JSON_EXTRACT(b.metadata_json,'$.pollCount')) AS UNSIGNED)>0
              AND CHAR_LENGTH(o.task_id)=69 AND o.task_id=a.async_task_id AND o.actor_id=87007301
              AND o.caller_service='agent-service' AND o.run_id='$run' AND o.session_id='$scene' AND o.context_id='$scene'")" == 1 ]] || { echo UVPC114_PHYSICAL_ACTUAL_SEND_GET_ORIGINAL_REMOTE_OWNER_NOT_PROVEN; return 1; }
        done
        [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM a2a_task_owner WHERE actor_id=87007301 AND run_id IN ('uvpc114-report-1','uvpc114-report-2')")" == 2 ]]
        echo UVPC114_NATIVE_ACTUAL_OFFICIAL_SEND_GET_TWO_ORIGINAL_REMOTE_TASKS_OK
        echo UVPC114_NATIVE_REAL_SAME_CASE_REPORT_AND_NORMAL_ASYNC_PATH_OK
        if [[ "${BK_UVPC116_NATIVE:-0}" == 1 ]]; then
            uvpc116_upgrade_and_start_candidate
        fi
        if [[ "${BK_UVPC114_CONTROL_NATIVE:-0}" == 1 ]]; then
            # 仅本轮独占只读观察：SDK Flux 真订阅后，原调用仍EXECUTING且原远端关联已持久。
            (
                local until=$((SECONDS+100)) acknowledged
                while (( SECONDS < until )); do
                    if grep -Fq 'A2A_ORIGINAL_RESUBSCRIBE_FLUX_SUBSCRIBED' "$logs/interview-$uvpc84_stage.log"; then
                        [[ "$(grep -Fc 'A2A_ORIGINAL_RESUBSCRIBE_FLUX_SUBSCRIBED' "$logs/interview-$uvpc84_stage.log")" == 1 ]]
                        acknowledged="$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_tool_invocation WHERE run_id='uvpc114-reconnect' AND capability_id='a2a:interview-agent' AND status='EXECUTING' AND remote_association_json IS NOT NULL")"
                        [[ "$acknowledged" == 1 ]]
                        printf '1\n' > "$w/uvpc114-reconnect-original-executing.tmp"
                        mv -- "$w/uvpc114-reconnect-original-executing.tmp" "$w/uvpc114-reconnect-original-executing"
                        echo UVPC114_REAL_SDK_SUBSCRIBED_AND_ORIGINAL_CALL_EXECUTING_BEFORE_MODEL_RELEASE_OK
                        exit 0
                    fi
                    sleep .05
                done
                echo UVPC114_REAL_SDK_SUBSCRIBED_ORIGINAL_CALL_NOT_OBSERVED
                exit 1
            ) &
            children[uvpc114observe]=$!
            if ! python3 "$p/packaged-studio52-native.py" uvpc114-controls "$w" "$gwport" "$viteport" | tee "$logs/uvpc114-controls.log"; then
                # 失败仍失败；在本轮独占真实进程清理前仅保留必要的原任务/控制各层计数。
                for control in reconnect cancel revoke; do
                    local control_run="uvpc114-$control" control_scene="uvpc114-control-$control"
                    local binding_diag task_diag events_diag call_diag
                    binding_diag="$(sale_mysql_root bk_auth -e "SELECT CONCAT_WS(':',COUNT(*),COUNT(DISTINCT execution_hash),COALESCE(SUM(actor_id=87007301 AND caller='agent-service' AND session_id='$control_scene'),0)) FROM auth_authorization_execution_binding WHERE run_id='$control_run'")"
                    task_diag="$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',COUNT(*),COALESCE(SUM(actor_id=87007301 AND caller_service='agent-service' AND session_id='$control_scene' AND context_id='$control_scene'),0),COALESCE(MAX(CHAR_LENGTH(task_id)),0)) FROM a2a_task_owner WHERE run_id='$control_run'")"
                    events_diag="$(sale_mysql_root bk_agent -e "SELECT CONCAT_WS(':',COALESCE(SUM(event_type='agent.started'),0),COALESCE(SUM(event_type='a2a.recovery.subscribing'),0),COALESCE(SUM(event_type='a2a.recovery.resubscribed'),0),COALESCE(SUM(event_type='a2a.recovery.cancelled'),0),COALESCE(SUM(event_type IN ('agent.completed','agent.failed')),0)) FROM agent_event_audit WHERE session_id='$control_scene' AND agent_id='interview-agent'")"
                    call_diag="$(sale_mysql_root bk_agent -e "SELECT CONCAT_WS(':',COUNT(*),COALESCE(SUM(remote_association_json IS NOT NULL),0),COALESCE(SUM(status='EXECUTING'),0),COALESCE(SUM(status='COMPLETED'),0),COALESCE(SUM(status='OUTCOME_UNKNOWN'),0)) FROM agent_tool_invocation WHERE run_id='$control_run' AND capability_id='a2a:interview-agent'")"
                    [[ "$binding_diag" =~ ^[0-9]+:[0-9]+:[0-9]+$ && "$task_diag" =~ ^[0-9]+:[0-9]+:[0-9]+$ && "$events_diag" =~ ^[0-9]+:[0-9]+:[0-9]+:[0-9]+:[0-9]+$ && "$call_diag" =~ ^[0-9]+:[0-9]+:[0-9]+:[0-9]+:[0-9]+$ ]]
                    printf 'UVPC114_SAFE_FAILED_CONTROL_LAYER_COUNTS %s bindings:distinct:scope=%s owner:scope:id_length=%s started:subscribing:resubscribed:cancelled:terminal=%s calls:accepted:executing:completed:unknown=%s\n' "$control" "$binding_diag" "$task_diag" "$events_diag" "$call_diag"
                done
                return 1
            fi
            wait "${children[uvpc114observe]}"
            unset 'children[uvpc114observe]'
            local resumed_sid cancelled_sid revoked_sid revoked_asset
            read -r resumed_sid cancelled_sid revoked_sid revoked_asset < <(python3 -c 'import json,sys; x={a["scenario"]:a for a in json.load(open(sys.argv[1]))}; print(x["reconnect"]["sessionId"],x["cancel"]["sessionId"],x["revoke"]["sessionId"],x["revoke"]["assetId"])' "$w/uvpc114-controls-witness.json")
            for n in "$resumed_sid" "$cancelled_sid" "$revoked_sid" "$revoked_asset"; do [[ "$n" =~ ^[1-9][0-9]*$ ]]; done
            [[ "$(sale_mysql_root bk_agent -e "SELECT CONCAT_WS(':',COUNT(*),SUM(user_id='87007301')) FROM agent_orchestration_run")" == '5:5' ]]
            [[ "$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',COUNT(*),SUM(actor_id=87007301),COUNT(DISTINCT run_id),COUNT(DISTINCT task_id),COUNT(DISTINCT session_id)) FROM a2a_task_owner")" == '5:5:5:5:5' ]]
            echo UVPC114_PHYSICAL_ONLY_FIVE_ORIGINAL_RUNS_AND_FIVE_ORIGINAL_REMOTE_OWNERS_OK
            for n in reconnect cancel; do
                local control_event=a2a.recovery.resubscribed
                [[ "$n" != cancel ]] || control_event=a2a.recovery.cancelled
                [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_event_audit a JOIN bk_interview.a2a_task_owner o ON a.async_task_id=o.task_id AND a.task_id=o.task_id
                   WHERE a.agent_id='interview-agent' AND a.event_type='$control_event' AND a.session_id='uvpc114-control-$n'
                     AND JSON_UNQUOTE(JSON_EXTRACT(a.metadata_json,'$.parentTaskId'))='uvpc114-$n'
                     AND o.run_id='uvpc114-$n' AND o.session_id=a.session_id AND o.context_id=a.session_id
                     AND o.actor_id=87007301 AND o.caller_service='agent-service' AND CHAR_LENGTH(o.task_id)=69")" == 1 ]] || { echo UVPC114_PHYSICAL_EXACT_ORIGINAL_REMOTE_CONTROL_NOT_PROVEN; return 1; }
                local binding_count
                binding_count="$(sale_mysql_root bk_auth -e "SELECT COUNT(DISTINCT execution_hash) FROM auth_authorization_execution_binding WHERE actor_id=87007301 AND caller='agent-service' AND run_id='uvpc114-$n' AND session_id='uvpc114-control-$n'")"
                [[ "$binding_count" =~ ^[0-9]+$ && "$binding_count" -ge 3 ]]
                printf 'UVPC114_SAFE_REAL_ORIGINAL_CONTROL_BINDINGS %s %s\n' "$n" "$binding_count"
            done
            [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_event_audit WHERE session_id='uvpc114-control-reconnect' AND event_type='a2a.recovery.cancelled'")" == 0 ]]
            echo UVPC114_PHYSICAL_REAL_REMOTE_RESUBSCRIBE_AND_CANCEL_ORIGINAL_BINDINGS_OK
            [[ "$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',COUNT(*),SUM(id=$resumed_sid AND status='IN_PROGRESS'),SUM(id IN ($cancelled_sid,$revoked_sid) AND status='QUESTIONS_CONFIRMED')) FROM interview_session WHERE id IN ($resumed_sid,$cancelled_sid,$revoked_sid) AND created_by_user_id=87007301")" == '3:1:2' ]]
            [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_event_audit WHERE session_id='uvpc114-control-revoke' AND agent_id='interview-agent' AND event_type='agent.completed'")" == 0 ]]
            # 原审批回复真实结束且原接受关联仍存在时，只验证权威本地未知回执；不推断远端取消或成功。
            [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_tool_invocation i
              JOIN bk_interview.a2a_task_owner o ON o.task_id=JSON_UNQUOTE(JSON_EXTRACT(i.remote_association_json,'$.remoteTaskId'))
              WHERE i.run_id='uvpc114-revoke' AND i.capability_id='a2a:interview-agent'
                AND i.status='OUTCOME_UNKNOWN' AND i.result_json IS NULL
                AND JSON_UNQUOTE(JSON_EXTRACT(i.remote_association_json,'$.request.taskId'))=o.task_id
                AND JSON_UNQUOTE(JSON_EXTRACT(i.remote_association_json,'$.request.parentTaskId'))=i.run_id
                AND JSON_UNQUOTE(JSON_EXTRACT(i.remote_association_json,'$.request.idempotencyKey'))=i.call_id
                AND JSON_UNQUOTE(JSON_EXTRACT(i.remote_association_json,'$.request.sessionId'))=o.session_id
                AND JSON_UNQUOTE(JSON_EXTRACT(i.remote_association_json,'$.request.structuredContext.userId'))='87007301'
                AND o.actor_id=87007301 AND o.caller_service='agent-service' AND o.run_id=i.run_id
                AND o.session_id='uvpc114-control-revoke' AND o.context_id=o.session_id AND CHAR_LENGTH(o.task_id)=69")" == 1 ]] || { echo UVPC114_PHYSICAL_REVOKED_ORIGINAL_ACCEPTED_UNKNOWN_NOT_PROVEN; return 1; }
            echo UVPC114_PHYSICAL_REVOKED_ORIGINAL_ACCEPTED_UNKNOWN_AND_NO_SUCCESS_OK
            [[ "$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(permission_code ORDER BY permission_code) FROM auth_role_permission WHERE role_id=87007325")" == 'interview.asset.submit' ]]
            [[ "$(sale_mysql_root bk_interview -e "SELECT CONCAT_WS(':',(SELECT COUNT(*) FROM interview_asset),(SELECT COUNT(*) FROM interview_report_task),(SELECT COUNT(*) FROM interview_report),(SELECT COUNT(*) FROM interview_report_task WHERE asset_id=$revoked_asset),(SELECT COUNT(*) FROM interview_report_task WHERE id=$rid AND report_id=$report_id AND status='SUCCEEDED'))")" == '2:1:1:0:1' ]]
            echo UVPC114_PHYSICAL_REVOKED_INFLIGHT_NO_REPORT_ORIGINAL_REPORT_IMMUTABLE_OK
            if [[ "${BK_UVPC_TICKET_SCOPE_NATIVE:-0}" == 1 ]]; then
                [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_tool_invocation WHERE run_id='uvpc114-revoke' AND status='OUTCOME_UNKNOWN' AND result_json IS NULL AND authorization_stop_json IS NOT NULL")" == 1 ]]
                [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_tool_invocation WHERE authorization_stop_json IS NOT NULL")" == 1 ]]
                echo UVPC_TICKET_NATIVE_ORIGINAL_AUTHORIZATION_STOP_CURRENT_PROJECTION_AND_UNKNOWN_OK
            fi
            echo UVPC114_NATIVE_FULL_NORMAL_CURRENT_SCOPE_SEND_STREAM_GET_CANCEL_RESUBSCRIBE_REPORT_AND_REVOCATION_OK
            if [[ "${BK_UVPC116_NATIVE:-0}" == 1 ]]; then
                uvpc116_rollback_and_return
            fi
        fi
        return 0
    fi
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
