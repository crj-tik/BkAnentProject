# 本轮独立回环目标，两套不同源发行组同库切换；不自动恢复任何原业务。
uvpc116_verify_groups() {
    uvpc116_old_root="$(realpath "${BK_UVPC116_OLD_ARTIFACT_ROOT:?需要独立封存的041e7b3原制品组}")"
    uvpc116_new_root="$artifact_root"
    [[ "$uvpc116_new_root" != "$uvpc116_old_root" ]]
    local manifest="$(realpath "${BK_UVPC116_NEW_SHA_FILE:?需要已验候选制品SHA清单}")"
    local -A old=(
        [auth-service]=b79f8e831d0904eb32c3569cb0ed8ff5d0e152a76bc44eb4d6715f4ddd3d1293
        [gateway]=e1948388be4be70f66e46cdd827da0176156dfba9654f64665ce5722d7ac3130
        [agent-service]=1b70ae5cfcfe4b59f389d0f1fef38c7db339611879c2acd4393365dfd655bd0b
        [memory-service]=2bb47f97e79fc2a5a2d4e6524ae5ee8360de20ad5c0e059abc9741998bc7b02f
        [interview-service]=18719479387bcb0433b005efe3c1ddf322050d8adc1d4f112ac20f916995e712)
    local -A candidate=()
    local service hash extra file
    while read -r hash service extra; do
        [[ "$hash" =~ ^[0-9a-f]{64}$ && -z "$extra" && -v 'old[$service]' && ! -v 'candidate[$service]' ]]
        candidate["$service"]="$hash"
    done < "$manifest"
    [[ "${#candidate[@]}" == 5 && "${candidate[agent-service]}" != "${old[agent-service]}" ]]
    for service in auth-service gateway agent-service memory-service interview-service; do
        file="$service/target/$service-1.0.0-SNAPSHOT.jar"
        [[ "$(sha256sum "$uvpc116_old_root/$file" | cut -d' ' -f1)" == "${old[$service]}" ]]
        [[ "$(sha256sum "$uvpc116_new_root/$file" | cut -d' ' -f1)" == "${candidate[$service]}" ]]
    done
    echo UVPC116_EXACT_SEALED_ORIGINAL_AND_DISTINCT_CANDIDATE_GROUPS_OK
}
uvpc116_wait_ack() {
    local phase="$1" end=$((SECONDS+90))
    until [[ -f "$w/uvpc116-$phase-ack" ]]; do
        kill -0 "${children[uvpc116witness]}" 2>/dev/null && ((SECONDS<end)) || return 1
        sleep .25
    done
}
uvpc116_stop_group() {
    local service pid end code
    for service in gateway agent interview memory auth; do
        # 仅停止本轮明确登记的子进程。Interview 有已接受未知的原下游调用；
        # Spring 自身30秒优雅关停之后仍需关闭Dubbo和连接池，不能从TERM起只等30秒。
        [[ -v 'children[$service]' ]] || { echo UVPC116_OWNED_APPLICATION_NOT_REGISTERED "$uvpc84_stage" "$service"; return 1; }
        pid="${children[$service]}"
        [[ "$pid" =~ ^[1-9][0-9]*$ ]] && kill -0 "$pid" 2>/dev/null || {
            echo UVPC116_OWNED_APPLICATION_NOT_RUNNING "$uvpc84_stage" "$service"; return 1;
        }
        echo UVPC116_OWNED_APPLICATION_GRACEFUL_STOP_STARTED "$uvpc84_stage" "$service"
        kill -TERM "$pid" 2>/dev/null || { echo UVPC116_OWNED_APPLICATION_TERM_NOT_SENT "$uvpc84_stage" "$service"; return 1; }
        end=$((SECONDS+75))
        while kill -0 "$pid" 2>/dev/null; do
            if (( SECONDS >= end )); then
                # 未退出即本轮严格失败；保留登记交既有trap清理，不得进入换版/数据摘要。
                echo UVPC116_OWNED_APPLICATION_GRACEFUL_STOP_TIMEOUT "$uvpc84_stage" "$service"
                return 1
            fi
            sleep .2
        done
        code=0; wait "$pid" || code=$?
        unset 'children[$service]'
        if [[ "$code" != 0 && "$code" != 143 ]]; then
            echo UVPC116_OWNED_APPLICATION_UNEXPECTED_EXIT "$uvpc84_stage" "$service" "$code"
            return 1
        fi
        echo UVPC116_OWNED_APPLICATION_STOPPED "$uvpc84_stage" "$service"
    done
    echo UVPC116_ALL_FIVE_PRIVATE_APPLICATIONS_STOPPED
}
# 审计也是原事实：每阶段原PK边界全列摘要不变，只有实际请求产生的精确拒绝事件可追加。
uvpc116_audit_checkpoint() {
    local point="$1" max rows digest
    read -r max rows < <(sale_mysql_root bk_agent -e "SELECT CONCAT_WS(' ',COALESCE(MAX(id),0),COUNT(*)) FROM agent_event_audit")
    [[ "$max" =~ ^[1-9][0-9]*$ && "$rows" =~ ^[1-9][0-9]*$ ]]
    digest="$(sale_mysql_root bk_agent -e 'SELECT * FROM agent_event_audit ORDER BY id' | sha256sum | cut -d' ' -f1)"
    [[ "$digest" =~ ^[0-9a-f]{64}$ ]]
    printf '%s %s %s\n' "$max" "$rows" "$digest" > "$logs/uvpc116-$point-audit-checkpoint.txt"
}
uvpc116_assert_audit_append() {
    local original="$1" observed="$2" prior_max prior_rows prior_digest now_max now_rows now_digest prefix_digest actual_prefix_count counts
    read -r prior_max prior_rows prior_digest < "$logs/uvpc116-$original-audit-checkpoint.txt"
    read -r now_max now_rows now_digest < "$logs/uvpc116-$observed-audit-checkpoint.txt"
    [[ "$prior_max" =~ ^[1-9][0-9]*$ && "$prior_rows" =~ ^[1-9][0-9]*$ && "$prior_digest" =~ ^[0-9a-f]{64}$ ]]
    [[ "$now_max" =~ ^[1-9][0-9]*$ && "$now_rows" =~ ^[1-9][0-9]*$ && "$now_digest" =~ ^[0-9a-f]{64}$ ]]
    actual_prefix_count="$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_event_audit WHERE id<=$prior_max")"
    prefix_digest="$(sale_mysql_root bk_agent -e "SELECT * FROM agent_event_audit WHERE id<=$prior_max ORDER BY id" | sha256sum | cut -d' ' -f1)"
    [[ "$actual_prefix_count" == "$prior_rows" && "$prefix_digest" == "$prior_digest" ]] || {
        echo UVPC116_PRIOR_AUDIT_ROWS_MUTATED_OR_MISSING "$original" "$observed"
        return 1
    }
    # observe(stage) 对两个原已完成report run 各执行一次真实外人工作流读取拒绝。
    # AgentPermissionService -> PermissionAuditService -> SessionEventAuditService 持久化，不能把拒绝日志当新工具调用。
    # 两个原报告的请求/会话/trace/当前请求人/原owner/原读权限精确一致，其余任何记录均拒绝。
    counts="$(sale_mysql_root bk_agent -e "
      SELECT CONCAT_WS(':',COUNT(*),
        COALESCE(SUM(task_id='uvpc114-report-1' AND session_id='uvpc114-scene-1' AND trace_id='uvpc114-report-1'),0),
        COALESCE(SUM(task_id='uvpc114-report-2' AND session_id='uvpc114-scene-2' AND trace_id='uvpc114-report-2'),0),
        COALESCE(SUM(event_type='security.permission_denied' AND agent_id='supervisor-agent'
          AND stage='security' AND content='Permission denied for workflow query'
          AND event_id REGEXP '^[0-9a-f-]{36}$' AND event_timestamp>0
          AND archived=0 AND archived_at_ms IS NULL AND deleted=0
          AND approval_id IS NULL AND artifact_id IS NULL AND async_task_id IS NULL
          AND async_workflow_id IS NULL AND gray_strategy_version IS NULL
          AND JSON_LENGTH(metadata_json)=8
          AND JSON_UNQUOTE(JSON_EXTRACT(metadata_json,'$.userId'))='87007303'
          AND JSON_UNQUOTE(JSON_EXTRACT(metadata_json,'$.ownerUserId'))='87007301'
          AND JSON_UNQUOTE(JSON_EXTRACT(metadata_json,'$.permissionCode'))='agent.workflow.read'
          AND JSON_UNQUOTE(JSON_EXTRACT(metadata_json,'$.action'))='workflow query'
          AND JSON_UNQUOTE(JSON_EXTRACT(metadata_json,'$.stage'))='security'
          AND JSON_UNQUOTE(JSON_EXTRACT(metadata_json,'$.phase'))='security'
          AND JSON_UNQUOTE(JSON_EXTRACT(metadata_json,'$.terminal'))='false'
          AND JSON_UNQUOTE(JSON_EXTRACT(metadata_json,'$.visibility'))='progress'),0))
      FROM agent_event_audit WHERE id>$prior_max")"
    [[ "$counts" =~ ^[0-9]+:[0-9]+:[0-9]+:[0-9]+$ ]]
    echo UVPC116_SAFE_NEW_AUDIT_COUNTS "$original" "$observed" "$counts"
    [[ "$now_max" -gt "$prior_max" && "$now_rows" -eq $((prior_rows+2)) && "$counts" == '2:1:1:2' ]] || {
        echo UVPC116_NEW_AUDIT_NOT_EXACT_ORIGINAL_DENIAL_PAIR "$original" "$observed"
        return 1
    }
    echo UVPC116_PRIOR_AUDIT_ALL_COLUMNS_EXACT_AND_TWO_REAL_DENIAL_EVENTS_APPENDED "$original" "$observed"
}
uvpc116_assert_digests() {
    local original="$1" observed="$2"
    if [[ "$original" == sealed && ( "$observed" == rollback || "$observed" == returned ) ]]; then
        # 保留两份完整33项摘要；单独以PK前缀和本阶段两条可证实的安全审计替代整表静态相等。
        if ! cmp -s <(awk '$1!="bk_agent.agent_event_audit"' "$logs/uvpc116-$original-digests.txt") \
          <(awk '$1!="bk_agent.agent_event_audit"' "$logs/uvpc116-$observed-digests.txt"); then
            echo UVPC116_PRESERVED_NON_AUDIT_FACTS_DIGEST_MISMATCH "$original" "$observed"
            return 1
        fi
        [[ "$(grep -c '^bk_agent.agent_event_audit ' "$logs/uvpc116-$original-digests.txt")" == 1 ]]
        [[ "$(grep -c '^bk_agent.agent_event_audit ' "$logs/uvpc116-$observed-digests.txt")" == 1 ]]
        if [[ "$observed" == rollback ]]; then
            uvpc116_assert_audit_append sealed rollback
        else
            # 包含旧组新追加两条在内的全部PK前缀须再完整不变，累计恰好四条实际拒绝审计。
            uvpc116_assert_audit_append rollback returned
        fi
        echo UVPC116_PRESERVED_NON_AUDIT_FACTS_EXACT_AND_AUDIT_APPEND_PROVEN "$original" "$observed"
    else
        if ! cmp -s "$logs/uvpc116-$original-digests.txt" "$logs/uvpc116-$observed-digests.txt"; then
            echo UVPC116_PRESERVED_FACTS_DIGEST_MISMATCH "$original" "$observed"
            return 1
        fi
        echo UVPC116_PRESERVED_FACTS_DIGESTS_EXACT "$original" "$observed"
    fi
}
uvpc116_boot_group() {
    local phase="$1"
    artifact_root="$2"
    uvpc84_stage="uvpc116-$phase"
    boot_auth_gateway "$uvpc84_stage"
    uvpc84_boot_memory_interview
    uvpc84_boot_agent
    echo UVPC116_ALL_FIVE_PRIVATE_APPLICATIONS_RESTARTED "$phase"
}
# 业务原事实逐表摘要，输出只包含固定表名与摘要；绝不输出正文、票据或签名。
uvpc116_snapshot() {
    local point="$1" database table digest name
    local -a tables=(
        bk_auth.auth_user_authorization_state bk_auth.auth_authorization_outbox bk_auth.auth_role_permission
        bk_auth.auth_user_role bk_auth.auth_authorization_policy bk_auth.auth_authorization_audit
        bk_agent.agent_workflow_checkpoint bk_agent.agent_workflow_approval_claim bk_agent.agent_event_audit
        bk_agent.agent_skill_snapshot bk_agent.agent_task_artifact
        bk_interview.interview_case bk_interview.interview_session bk_interview.interview_question
        bk_interview.interview_turn bk_interview.interview_turn_receipt bk_interview.interview_participant_ticket
        bk_interview.interview_asset bk_interview.interview_report_task bk_interview.interview_report bk_interview.a2a_task_owner
        bk_memory.memory_conversation bk_memory.memory_message bk_memory.memory_receive_permit
        bk_memory.memory_receive_event bk_memory.memory_result_admission
        bk_memory.session_shared_memory bk_memory.task_artifact_memory)
    {
        for name in "${tables[@]}"; do
            database="${name%.*}"; table="${name#*.}"
            digest="$("${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqldump" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$mysql_port" -uroot \
                --single-transaction --skip-lock-tables --no-tablespaces --no-create-info --skip-comments --skip-dump-date --skip-extended-insert --order-by-primary --set-gtid-purged=OFF "$database" "$table" | sha256sum | cut -d' ' -f1)"
            [[ "$digest" =~ ^[0-9a-f]{64}$ ]] || return 1
            printf '%s %s\n' "$name" "$digest"
        done
        # 租期、连接和nonce是运行时事实，原run/原执行绑定和原调用仍全部对账。
        sale_mysql_root bk_agent -e 'SELECT run_id,user_id,request_json,cancel_requested FROM agent_orchestration_run ORDER BY run_id' | sha256sum | sed 's/  -$/  agent_run_identity/'
        sale_mysql_root bk_agent -e 'SELECT run_id,call_id,capability_id,arguments_hash,arguments_json,status,result_json,remote_association_json,updated_at_ms,execution_metadata_json FROM agent_tool_invocation ORDER BY run_id,call_id' | sha256sum | sed 's/  -$/  original_call_columns/'
        if [[ "$point" != before3080 && "$point" != after3080 && "$point" != repeat3080 ]]; then
            sale_mysql_root bk_agent -e 'SELECT run_id,call_id,authorization_stop_json FROM agent_tool_invocation ORDER BY run_id,call_id' | sha256sum | sed 's/  -$/  authorization_stop/'
        fi
        # 不查询Binding原摘要内容；已存在的原正式业务执行绑定完整摘要（不包含普通新读请求）。
        sale_mysql_root bk_auth -e "SELECT * FROM auth_authorization_execution_binding WHERE run_id IN ('uvpc114-report-1','uvpc114-report-2','uvpc114-reconnect','uvpc114-cancel','uvpc114-revoke') ORDER BY ingress_request_hash" | sha256sum | sed 's/  -$/  original_execution_bindings/'
        sale_mysql_root bk_agent -e "SELECT migration_id,file_sha256,check_sha256,applied_at FROM bk_schema_migration WHERE migration_id<>'agent-original-authorization-stop-20261224-v1' ORDER BY migration_id" | sha256sum | sed 's/  -$/  original_migration_ledger/'
    } > "$logs/uvpc116-$point-digests.txt"
}
uvpc116_upgrade_and_start_candidate() {
    local before after ticket_count
    python3 "$p/packaged-studio52-native.py" uvpc116-cross-group "$w" "$gwport" "$viteport" >"$logs/uvpc116-cross-group.log" 2>&1 &
    children[uvpc116witness]=$!
    uvpc116_wait_ack baseline
    mkdir "$w/uvpc116-classes"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/auth-lib/BOOT-INF/lib/*" -d "$w/uvpc116-classes" "$p/PackagedUvpc111Freshness.java"
    local prior_revision
    prior_revision="$(sale_mysql_root bk_auth -e "SELECT permission_revision FROM auth_user_authorization_state WHERE user_id=87007301")"
    uvpc116_signed_current "$prior_revision" original-report-before
    [[ "$(wc -l < "$w/uvpc116-turn-model-count")" == 1 ]]
    uvpc116_stop_group
    uvpc116_snapshot before3080
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='bk_agent' AND TABLE_NAME='agent_tool_invocation' AND COLUMN_NAME='authorization_stop_json'")" == 0 ]]
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_tool_invocation")" -gt 0 ]]
    local -a migrate=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
        BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
        MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
    "${migrate[@]}" >"$logs/uvpc116-3080-upgrade.log" 2>&1
    grep -Fx 'Verified agent-original-authorization-stop-20261224-v1' "$logs/uvpc116-3080-upgrade.log" >/dev/null
    [[ "$(sale_mysql_root bk_agent < "$root/docker/mysql/checks/agent-original-authorization-stop.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_agent -e 'SELECT COUNT(*) FROM agent_tool_invocation WHERE authorization_stop_json IS NOT NULL')" == 0 ]]
    uvpc116_snapshot after3080
    uvpc116_assert_digests before3080 after3080
    before="$(sale_mysql_root bk_agent -e "SELECT CONCAT(file_sha256,':',check_sha256,':',applied_at) FROM bk_schema_migration WHERE migration_id='agent-original-authorization-stop-20261224-v1'")"
    "${migrate[@]}" >"$logs/uvpc116-3080-repeat.log" 2>&1
    grep -Fx 'Verified previously applied agent-original-authorization-stop-20261224-v1' "$logs/uvpc116-3080-repeat.log" >/dev/null
    [[ -n "$before" && "$(sale_mysql_root bk_agent -e "SELECT CONCAT(file_sha256,':',check_sha256,':',applied_at) FROM bk_schema_migration WHERE migration_id='agent-original-authorization-stop-20261224-v1'")" == "$before" ]]
    uvpc116_snapshot repeat3080
    uvpc116_assert_digests before3080 repeat3080
    echo UVPC116_REAL_299_TO_300_3080_REPEAT_AND_NONEMPTY_OLD_HISTORY_EXACT_OK
    uvpc116_boot_group candidate "$uvpc116_new_root"
    touch "$w/uvpc116-candidate-ready"
    uvpc116_wait_ack candidate
    uvpc116_signed_current "$prior_revision" original-report-before
}
uvpc116_signed_current() {
    local rev="$1" profile="${2:-original-report-revoked}" redis_cli="$(dirname "$redis_bin")/redis-cli" end=$((SECONDS+28))
    [[ "$rev" =~ ^[1-9][0-9]*$ ]]
    # 只核当前原合成身份的已明示角色事实，不从观察到的签名反推预期范围。
    local expected='business.review.create.store,business.review.observation.read.store,business.review.plan.confirm.store,business.review.plan.write.store,business.review.read.store,interview.asset.submit,interview.assist'
    case "$profile" in
      original-report-before) expected+=',interview.report.generate' ;;
      original-report-revoked) ;;
      *) return 1 ;;
    esac
    [[ "$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(DISTINCT rp.permission_code ORDER BY rp.permission_code SEPARATOR ',') FROM auth_user_role u JOIN auth_role r ON r.id=u.role_id JOIN auth_role_permission rp ON rp.role_id=r.id JOIN auth_permission p ON p.permission_code=rp.permission_code WHERE u.user_id=87007301 AND u.active=1 AND r.active=1 AND r.deleted=0 AND p.active=1 AND u.valid_from IS NULL AND u.valid_until IS NULL")" == "$expected" ]] || {
      echo UVPC116_EXPLICIT_ORIGINAL_ROLE_FACT_NOT_PROVEN "$profile"
      return 1
    }
    local diag="$logs/uvpc116-${uvpc84_stage}-${profile}-signed-check.log"
    until {
      REDISCLI_AUTH="$redis_reader" LD_LIBRARY_PATH="${BK_SALE_REDIS_LIBRARY_PATH:-}" "$redis_cli" -h 127.0.0.1 -p "$redisport" --user agent-authz-reader --raw GET 'authz:{87007301}:head'
      REDISCLI_AUTH="$redis_writer" LD_LIBRARY_PATH="${BK_SALE_REDIS_LIBRARY_PATH:-}" "$redis_cli" -h 127.0.0.1 -p "$redisport" --user authz-writer --raw GET "authz:{87007301}:snapshot:$rev"
    } | env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 BK_UVPC111_AUTHORIZATION_NATIVE=1 BK_UVPC116_NATIVE=1 "$java_bin" -cp "$w/uvpc116-classes:$w/auth-lib/BOOT-INF/lib/*" PackagedUvpc111Freshness live "$w/auth.pub" 87007301 "$rev" "$profile" 2>"$diag"; do
      ((SECONDS<end)) || { cat "$diag"; return 1; }
      sleep 1
    done
}
uvpc116_rollback_and_return() {
    local event rev end ticket_id revoked_id sid
    read -r event rev < <(python3 -c 'import json,sys; a=json.load(open(sys.argv[1])); print(a["eventId"],a["revision"])' "$w/uvpc116-event.json")
    [[ "$event" =~ ^[0-9a-f-]{36}$ && "$rev" =~ ^[1-9][0-9]*$ ]]
    end=$((SECONDS+30))
    until [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_authorization_outbox WHERE event_id='$event' AND status='PUBLISHED' AND JSON_LENGTH(affected_users)=1")" == 1 ]]; do
      ((SECONDS<end)) || return 1
      sleep 1
    done
    [[ "$(sale_mysql_root bk_auth -e "SELECT permission_revision FROM auth_user_authorization_state WHERE user_id=87007301")" == "$rev" ]]
    uvpc116_signed_current "$rev"
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_tool_invocation WHERE run_id='uvpc114-revoke' AND status='OUTCOME_UNKNOWN' AND result_json IS NULL AND authorization_stop_json IS NOT NULL")" == 1 ]]
    [[ "$(sale_mysql_root bk_agent -e "SELECT COUNT(*) FROM agent_tool_invocation WHERE authorization_stop_json IS NOT NULL")" == 1 ]]
    [[ "$(sale_mysql_root bk_memory -e 'SELECT COUNT(*) FROM memory_receive_permit')" -gt 0 ]]
    [[ "$(sale_mysql_root bk_memory -e 'SELECT COUNT(*) FROM memory_receive_event')" -gt 0 ]]
    read -r sid ticket_id revoked_id < <(python3 -c 'import json,sys;a=json.load(open(sys.argv[1]));print(a["sessionId"],a["credentialId"],a["revokedCredentialId"])' "$w/uvpc116-original-ticket-witness.json")
    for x in "$sid" "$ticket_id" "$revoked_id"; do [[ "$x" =~ ^[1-9][0-9]*$ ]]; done
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_participant_ticket WHERE session_id=$sid AND user_id=87007302 AND purpose='READ' AND ((id=$ticket_id AND revoked_at IS NULL) OR (id=$revoked_id AND revoked_at IS NOT NULL)) AND ticket_hash REGEXP '^[a-f0-9]{64}$'")" == 2 ]]
    [[ "$(sale_mysql_root bk_interview -e "SELECT COUNT(*) FROM interview_turn_receipt WHERE session_id=$sid AND request_key='uvpc116-original-turn' AND actor_id=87007302 AND receipt_status='COMPLETED'")" == 1 ]]
    echo UVPC116_REAL_PUBLISHED_OUTBOX_SIGNED_REVISION_PERMIT_ORIGINAL_TICKET_AND_UNKNOWN_FACT_OK
    uvpc116_stop_group
    uvpc116_snapshot sealed
    uvpc116_audit_checkpoint sealed
    # 原独立库数据不恢复、不重建；只切换完整五个同等安全的已封旧制品。
    uvpc116_boot_group rollback "$uvpc116_old_root"
    touch "$w/uvpc116-rollback-ready"
    uvpc116_wait_ack rollback
    uvpc116_signed_current "$rev"
    uvpc116_stop_group
    uvpc116_snapshot rollback
    uvpc116_audit_checkpoint rollback
    uvpc116_assert_digests sealed rollback
    echo UVPC116_REAL_FIVE_OLD_APPLICATIONS_AUTHORIZED_HISTORY_UNKNOWN_AND_ALL_ORIGINAL_DIGESTS_OK
    uvpc116_boot_group returned "$uvpc116_new_root"
    touch "$w/uvpc116-returned-ready"
    uvpc116_wait_ack returned
    wait "${children[uvpc116witness]}"
    unset 'children[uvpc116witness]'
    uvpc116_signed_current "$rev"
    uvpc116_stop_group
    uvpc116_snapshot returned
    uvpc116_audit_checkpoint returned
    uvpc116_assert_digests sealed returned
    [[ "$(wc -l < "$w/uvpc116-turn-model-count")" == 1 ]]
    [[ "$(grep -c '"stage": "report_worker"' "$w/uvpc114-observed")" == 1 ]]
    echo UVPC116_REAL_PUBLISHED_OUTBOX_PERMITS_RECEIPTS_ORIGINAL_TASKS_AND_DATA_INTACT_NO_REEXECUTION_OK
    echo UVPC116_REAL_DISTINCT_GROUP_ROLLBACK_AND_RETURN_COMPLETE_OK
}
