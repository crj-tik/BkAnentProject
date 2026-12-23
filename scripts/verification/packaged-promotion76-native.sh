# 只给当前隔离原生栈装配既有受签入口，不给正式服务自动开 MCP 或权限。
promotion76_start_model(){
    [[ "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo &&
       -z "$(awk 'NR>1 && $1!="lo"{print $1}' /proc/net/route)" &&
       -z "$(awk 'NF && $NF!="lo"{print $NF}' /proc/net/ipv6_route)" ]] || return 64
    : > "$w/promotion76-isolated"
    [[ "${studio41_approval_binding:-0}" == 0 ]] || : > "$w/studio41-approval-binding"
    [[ "${studio54_pagination:-0}" == 0 ]] || : > "$w/studio54-pagination"
    [[ "$studio44_direct_write" == 0 ]] || : > "$w/studio44-direct-write"
    [[ "$promotion76_text_only" == 0 ]] || : > "$w/promotion76-text-only"
    python3 "$p/packaged-promotion76-model.py" "$w" > "$logs/promotion76-model.log" 2>&1 &
    local pid=$!
    pids+=("$pid")
    local attempt
    for attempt in $(seq 1 40); do
        [[ ! -s "$w/promotion76-model-port" ]] || break
        kill -0 "$pid" || return 1
        sleep .1
    done
    promotion76_model_port="$(cat "$w/promotion76-model-port")"
    [[ "$promotion76_model_port" =~ ^[0-9]{1,5}$ ]]
}
promotion76_prepare_pure_role(){
    [[ -f "$w/promotion76-isolated" && "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT((SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      ':',(SELECT COUNT(*) FROM auth_role WHERE role_code='PLATFORM_ADMIN' AND active=1 AND deleted=0 AND assignable=0),
      ':',(SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id WHERE r.role_code='PLATFORM_ADMIN'),
      ':',(SELECT COUNT(*) FROM user_account u JOIN auth_user_authorization_state s ON s.user_id=u.id
             WHERE u.id=101 AND u.username='pilot-admin' AND u.tenant_code='rehearsal' AND u.deleted=0
               AND u.account_status='ACTIVE' AND s.status='ACTIVE'))")" == 0:1:0:1 ]]
    # 这里只生成已经处于纯角色状态的空白目标夹具；不代表已有环境的迁移/授权。
    # 准备角色的历史预置清单不直接继承给合成管理员，只保留本轮真实组织与角色管理两项。
    sale_mysql_root bk_auth >/dev/null <<'SQL'
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
DELETE p FROM auth_role_permission p JOIN auth_role r ON r.id=p.role_id
 WHERE r.role_code='PLATFORM_ADMIN' AND p.permission_code NOT IN ('auth.users.manage','auth.roles.manage');
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p
  ON p.permission_code IN ('auth.users.manage','auth.roles.manage') AND p.active=1
 WHERE r.role_code='PLATFORM_ADMIN' AND r.active=1 AND r.deleted=0
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
INSERT INTO auth_user_role(user_id,role_id)
 SELECT u.id,r.id FROM user_account u CROSS JOIN auth_role r
 WHERE u.id=101 AND u.username='pilot-admin' AND u.tenant_code='rehearsal' AND r.role_code='PLATFORM_ADMIN';
UPDATE user_account SET business_admin=0 WHERE id=101 AND username='pilot-admin' AND tenant_code='rehearsal';
UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1 AND role_only_mode=0
 AND (SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id
       WHERE g.user_id=101 AND g.active=1 AND r.role_code='PLATFORM_ADMIN')=1;
COMMIT;
SQL
    [[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT((SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      ':',(SELECT GROUP_CONCAT(p.permission_code ORDER BY p.permission_code) FROM auth_role_permission p
            JOIN auth_role r ON r.id=p.role_id WHERE r.role_code='PLATFORM_ADMIN'),
      ':',(SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id
            JOIN user_account u ON u.id=g.user_id WHERE r.role_code='PLATFORM_ADMIN'
              AND g.active=1 AND u.id=101 AND u.business_admin=0))")" == '1:auth.roles.manage,auth.users.manage:1' ]]
    echo PROMOTION76_NATIVE_FRESH_ROLE_ONLY_EXACT_SYNTHETIC_ADMIN_NOT_A_TARGET_MIGRATION_OK | tee -a "$logs/result.log"
}
promotion76_seed(){
    [[ "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    local retired owner_grants peer_grants
    # 基线动作由 Auth 签名上下文给出，不是角色权限；不能为夹具重新启用目录码。
    retired="$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(permission_code ORDER BY permission_code)
      FROM auth_permission WHERE active=0 AND permission_code IN ('customer.create','customer.read','listing.create','listing.read')")"
    [[ "$retired" == 'customer.create,customer.read,listing.create,listing.read' ]] ||
      { echo PROMOTION76_NATIVE_FIXTURE_BASELINE_CATALOG_MISMATCH >&2; return 1; }
    sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role(id,role_code,role_name) VALUES
 (230,'PROMO76_OWNER','推广隔离经办员'),(231,'PROMO76_PEER','推广隔离同店对照人');
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 230,'pilot-promotion76-owner',password_hash,'推广隔离合成经办','PROMO76_OWNER',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 231,'pilot-promotion76-peer',password_hash,'推广隔离合成同店对照','PROMO76_PEER',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (230,'ACTIVE'),(231,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES (230,230),(231,231);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (230,881,1),(231,881,1);
INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (230,'BROKER',9301),(231,'BROKER',9302);
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 230,permission_code FROM auth_permission WHERE active=1 AND permission_code IN
 ('marketing.content.create.own','marketing.content.read.own','marketing.content.review.own','marketing.campaign.prepare',
  'marketing.campaign.read','marketing.campaign.publish','marketing.channel.douyin.publish','listing.status.update.own');
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 231,permission_code FROM auth_permission WHERE active=1 AND permission_code IN
 ('marketing.content.read.own','marketing.campaign.read','marketing.campaign.prepare');
SQL
    # 只给合成原作者确切专有限权；实际创建/读取仍走签名基线、归属和本单状态。
    owner_grants="$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(permission_code ORDER BY permission_code)
       FROM auth_role_permission WHERE role_id=230")"
    peer_grants="$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(permission_code ORDER BY permission_code)
       FROM auth_role_permission WHERE role_id=231")"
    [[ "$owner_grants" == 'listing.status.update.own,marketing.campaign.prepare,marketing.campaign.publish,marketing.campaign.read,marketing.channel.douyin.publish,marketing.content.create.own,marketing.content.read.own,marketing.content.review.own' &&
       "$peer_grants" == 'marketing.campaign.prepare,marketing.campaign.read,marketing.content.read.own' ]] ||
      { echo PROMOTION76_NATIVE_FIXTURE_RESTRICTED_ROLE_MISMATCH >&2; return 1; }
    # 旧兼容流程只允许明确的模拟目标且禁止启动 dispatcher，真实 Broker 另由 V2 严格验收。
    sale_mysql_root bk_marketing -e "INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active,default_account)
      VALUES(9876,'DOUYIN','promotion76-isolated-not-an-external-account','marketing.channel.douyin.publish','SIMULATED',1,0)"
    echo PROMOTION76_NATIVE_EXACT_FIXTURE_ROLE_AND_UNGRANTED_BASELINE_OK | tee -a "$logs/result.log"
}
promotion76_physical(){
    local phase="$1" expected_text="$promotion76_text_only"
    case "$phase" in warm|cold) ;; *) return 64 ;; esac
    local expected_plans=1
    [[ "$studio44_direct_write" == 0 ]] || expected_plans=2
    local expected_reads=1
    [[ "$phase" == warm ]] || expected_reads=2
    # 以真工具调用和原对象表对账，不能凭模型的完成文本声称写入成功。
    [[ "$(sale_mysql_root bk_agent -e "
       SELECT COUNT(*) FROM agent_tool_invocation i JOIN agent_orchestration_run r ON r.run_id=i.run_id
        WHERE i.run_id IN ('promotion76-mcp-receipt-warm','promotion76-mcp-receipt-cold') AND r.user_id='230'
          AND i.capability_id='mcp:marketing-mcp-server:getMarketingCampaignReceipt'
          AND i.status='COMPLETED' AND i.result_json IS NOT NULL;")" == "$expected_reads" ]]
    [[ "$(sale_mysql_root bk_agent -e "
       SELECT COUNT(*) FROM agent_tool_invocation i JOIN agent_orchestration_run r ON r.run_id=i.run_id
        WHERE i.run_id='promotion76-mcp-draft' AND r.user_id='230'
          AND i.capability_id='mcp:marketing-mcp-server:createMarketingContentDraft'
          AND i.status='COMPLETED' AND i.result_json IS NOT NULL;")" == "$expected_text" ]]
    [[ "$(sale_mysql_root bk_agent -e "
       SELECT COUNT(*) FROM agent_tool_invocation WHERE run_id='promotion76-mcp-after-revoke' AND capability_id LIKE 'mcp:%';")" == 0 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE role_id=230 AND permission_code IN ('marketing.content.read.own','marketing.campaign.read')")" == 2 ]]
    [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_role_permission WHERE role_id=230')" == 2 ]]
    [[ "$(sale_mysql_root bk_marketing -e "
        SELECT CONCAT((SELECT COUNT(*) FROM marketing_content WHERE owner_user_id=230 AND owner_broker_id=9301
                  AND copywriting='PROMOTION_76_TEXT_ONLY' AND title='PROMOTION_76_TEXT_ONLY'
                  AND status='DRAFT' AND audit_status='DRAFT'
                  AND asset_urls IS NULL
                  AND cover_image_url IS NULL AND video_url IS NULL),
          ':',(SELECT COUNT(*) FROM marketing_campaign_plan WHERE owner_user_id=230 AND data_mode='SIMULATED'),
          ':',(SELECT COUNT(*) FROM marketing_campaign_publish_attempt WHERE data_mode='SIMULATED' AND status='ACCEPTED' AND external_publish_id IS NULL),
          ':',(SELECT COUNT(*) FROM marketing_campaign_outbox WHERE state='PENDING'))")" == "$expected_text:$expected_plans:1:1" ]]

    if [[ "$studio44_direct_write" == 1 ]]; then
        # 精确核原接受键与冻结未完成计划，不能只看总数。
        [[ "$(sale_mysql_root bk_marketing -e "
            SELECT CONCAT_WS(':',
              (SELECT COUNT(*) FROM marketing_campaign_plan p
                 WHERE p.owner_user_id=230 AND p.data_mode='SIMULATED' AND p.status='CONFIRMED'
                   AND EXISTS (SELECT 1 FROM marketing_campaign_publish_request q
                        WHERE q.plan_id=p.plan_id AND q.owner_user_id=230 AND q.request_id='promotion76-simulated-original')),
              (SELECT COUNT(*) FROM marketing_campaign_plan p
                 WHERE p.owner_user_id=230 AND p.data_mode='SIMULATED' AND p.status='PREPARED'
                   AND NOT EXISTS (SELECT 1 FROM marketing_campaign_publish_request q WHERE q.plan_id=p.plan_id)
                   AND NOT EXISTS (SELECT 1 FROM marketing_campaign_publish_receipt r WHERE r.plan_id=p.plan_id)
                   AND NOT EXISTS (SELECT 1 FROM marketing_campaign_publish_attempt a WHERE a.plan_id=p.plan_id)),
              (SELECT COUNT(*) FROM marketing_campaign_publish_request WHERE owner_user_id=230),
              (SELECT COUNT(*) FROM marketing_campaign_publish_receipt WHERE request_id='studio44-stale-original'),
              (SELECT COUNT(*) FROM marketing_content WHERE owner_user_id=230
                 AND title='推广历史隔离' AND audit_status='REJECTED' AND status='DRAFT'))")" == '1:1:1:0:1' ]]
        echo "STUDIO44_NATIVE_MYSQL_ONE_SIMULATED_ORIGINAL_AND_ONE_STALE_NO_ADDITIONAL_ATTEMPT_OK $phase"
    fi
    echo "PROMOTION76_NATIVE_EXACT_DB_OWNER_ORIGINAL_SIMULATED_RECEIPT_AND_NO_LEGACY_SEND_OK $phase"
}
promotion76_snapshot(){
    sale_mysql_root bk_marketing -e "
      SELECT id,listing_id,owner_user_id,owner_broker_id,audit_status,status,SHA2(copywriting,256)
        FROM marketing_content WHERE owner_user_id IN (230,231) ORDER BY id;
      SELECT plan_id,owner_user_id,plan_version,snapshot_hash,status FROM marketing_campaign_plan ORDER BY plan_id;
      SELECT receipt_id,plan_id,request_id,status,data_mode FROM marketing_campaign_publish_receipt ORDER BY receipt_id;
      SELECT receipt_id,attempt_id,target_index,attempt_version,status,data_mode,external_publish_id
        FROM marketing_campaign_publish_attempt ORDER BY attempt_id;
      SELECT attempt_id,state FROM marketing_campaign_outbox ORDER BY attempt_id;"
}

promotion76_wait_marketing_http(){
    local deadline=$((SECONDS+120))
    until curl --noproxy '*' --max-time 2 -fsS "http://127.0.0.1:$marketingport/marketing/health" >/dev/null 2>&1; do
        kill -0 "${app_pids[marketing]}" && (( SECONDS < deadline )) || return 1
        sleep .25
    done
}


studio41_migration_rehearsal() {
    [[ "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    local name=bk_studio41_migration_probe
    sale_mysql_root -e "CREATE DATABASE $name"
    # 同一隔离 MySQL 另建旧表形状，演练实物升级及重复执行；不改实际 bk_agent 历史。
    sed "s/^USE bk_agent;$/USE $name;/" "$root/sql/migrations/20260918_agent_workflow_approval_claim.sql" | sale_mysql_root
    sale_mysql_root "$name" -e "INSERT INTO agent_workflow_approval_claim
       (approval_id,task_id,session_id,approval_version,decision_status,result_json)
       VALUES ('synthetic-old-approval','synthetic-old-task','synthetic-old-session',1,'COMPLETED','{}')"
    local before after pass
    before="$(sale_mysql_root "$name" -e 'SELECT id,approval_id,task_id,session_id,approval_version,decision_status,result_json,updated_at FROM agent_workflow_approval_claim' | sha256sum)"
    for pass in first repeat; do
        sed "s/^USE bk_agent;$/USE $name;/" "$root/sql/migrations/20261223_studio_approval_binding.sql" | sale_mysql_root >/dev/null
        [[ "$(sale_mysql_root "$name" < "$root/docker/mysql/checks/studio-approval-binding.sql")" == 1 ]]
        [[ "$(sale_mysql_root "$name" -e 'SELECT COUNT(*) FROM agent_workflow_approval_claim WHERE approval_subject_hash IS NULL AND approval_decision_hash IS NULL')" == 1 ]]
    done
    after="$(sale_mysql_root "$name" -e 'SELECT id,approval_id,task_id,session_id,approval_version,decision_status,result_json,updated_at FROM agent_workflow_approval_claim' | sha256sum)"
    [[ "$before" == "$after" ]]
    grep -Fx 'Verified studio-approval-binding-20261223-v1' "$logs/mysql-migrations.log" >/dev/null
    echo STUDIO41_NATIVE_FRESH_MANAGED_AND_LEGACY_TABLE_UPGRADE_REPEAT_WITHOUT_BACKFILL_OK
}

studio41_physical() {
    local phase="$1" target="w.creation_request_id IN ('STUDIO41_REAL_ORIGINAL','STUDIO41_REVOKED')"
    [[ "$phase" == warm || "$phase" == cold ]]
    [[ "$(sale_mysql_root bk_agent -e "
       SELECT CONCAT_WS(':', COUNT(*), SUM(c.approval_version IS NOT NULL AND
             c.approval_subject_hash REGEXP '^[a-f0-9]{64}$' AND c.approval_decision_hash REGEXP '^[a-f0-9]{64}$'),
             SUM(c.decision_status='COMPLETED' AND c.result_json IS NOT NULL), COUNT(DISTINCT c.approval_subject_hash))
       FROM agent_workflow_approval_claim c
       JOIN studio_run r ON r.run_id=c.task_id
       JOIN studio_work w ON w.work_id=r.work_id AND w.session_id=c.session_id WHERE $target")" == '3:3:3:3' ]]
    [[ "$(sale_mysql_root bk_agent -e "
       SELECT CONCAT_WS(':', COUNT(*), SUM(i.status='COMPLETED'), SUM(i.status='REJECTED'),
              SUM(i.arguments_hash=SHA2(i.arguments_json,256)))
       FROM agent_tool_invocation i
       JOIN studio_run r ON r.run_id=i.run_id
       JOIN studio_work w ON w.work_id=r.work_id WHERE $target AND i.call_id LIKE 'studio41-call-%'")" == '3:2:1:3' ]]
    [[ "$(sale_mysql_root bk_marketing -e "
       SELECT CONCAT_WS(':',SUM(copywriting='STUDIO41_APPROVED_TEXT' AND status='DRAFT' AND audit_status='DRAFT'),
              SUM(copywriting='STUDIO41_REVOKED_TEXT')) FROM marketing_content WHERE owner_user_id=230")" == '1:0' ]]
    echo "STUDIO41_NATIVE_PHYSICAL_APPROVAL_SUBJECTS_ACTUAL_ARGUMENT_HASHES_AND_ONE_PURE_DRAFT_OK $phase"
}

studio41_snapshot() {
    sale_mysql_root bk_agent -e "
       SELECT c.approval_id,c.task_id,c.session_id,c.approval_version,c.approval_subject_hash,
              c.approval_decision_hash,c.decision_status,SHA2(c.result_json,256)
       FROM agent_workflow_approval_claim c JOIN studio_run r ON r.run_id=c.task_id
       JOIN studio_work w ON w.work_id=r.work_id
       WHERE w.creation_request_id IN ('STUDIO41_REAL_ORIGINAL','STUDIO41_REVOKED') ORDER BY c.approval_id;
       SELECT i.run_id,i.call_id,i.arguments_hash,i.status,SHA2(i.result_json,256)
       FROM agent_tool_invocation i JOIN studio_run r ON r.run_id=i.run_id
       JOIN studio_work w ON w.work_id=r.work_id
       WHERE w.creation_request_id IN ('STUDIO41_REAL_ORIGINAL','STUDIO41_REVOKED') ORDER BY i.run_id,i.call_id;"
}

studio41_old_read() {
    local name=agent pid="${app_pids[agent]}" i ordinal=-1 end=$((SECONDS+45))
    kill "$pid"
    while kill -0 "$pid" 2>/dev/null; do (( SECONDS < end )) || return 1; sleep .2; done
    wait "$pid" || true
    unset 'app_pids[agent]'
    local -n configured=packaged_agent_argv
    local -a saved=("${configured[@]}")
    local async_index=-1 saved_stage="$app_stage"
    for i in "${!configured[@]}"; do
        if [[ "${configured[$i]}" == -cp && "${configured[i+2]:-}" == org.springframework.boot.loader.launch.PropertiesLauncher ]]; then ordinal=$((i+1)); fi
        if [[ "${configured[$i]}" == --agent.distributed.async-runtime.enabled=true ]]; then async_index=$i; fi
    done
    (( ordinal >= 0 && async_index >= 0 )) && [[ "${configured[$ordinal]}" == "$root/agent-service/target/agent-service-1.0.0-SNAPSHOT.jar" ]] || return 1
    configured[$ordinal]="$studio41_old_jar"
    configured[$async_index]=--agent.distributed.async-runtime.enabled=false
    app_stage=-studio41-old-read
    launch_packaged_app "$name" --marketing.publication.application-v2.enabled=true
    configured=("${saved[@]}")
    app_stage="$saved_stage"
    wait_frontend_mq_app_rpc "$name"
    local ready=$((SECONDS+75))
    until curl --noproxy '*' --max-time 2 -fsS "http://127.0.0.1:$agentport/agent/health" >/dev/null 2>&1; do
        kill -0 "${app_pids[agent]}" && (( SECONDS < ready )) || return 1
        sleep .25
    done
    python3 "$p/packaged-promotion76-native.py" "$gwport" "$w" studio41-old-read "$marketingport"
    diff -q "$w/studio41-claims.before" <(studio41_snapshot)
    echo STUDIO41_NATIVE_OLD_AGENT_BINARY_REAL_AUTHORIZED_GET_AND_ALL_APPROVAL_FACTS_UNCHANGED_OK
}
