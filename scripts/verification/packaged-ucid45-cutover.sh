#!/usr/bin/env bash
# 由现有原生 source-only runner 加载，受控地只切三域真实制品，不回滚数据库所有权。
ucid45_seed_authority(){
    [[ "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    if [[ "${ucid45_pure_role:-0}" != 1 ]]; then
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_user_role(user_id,role_id)
 SELECT 101,id FROM auth_role WHERE role_code='PLATFORM_ADMIN' AND active=1 AND deleted=0
 ON DUPLICATE KEY UPDATE role_id=VALUES(role_id);
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p
   ON p.permission_code='auth.business-identity.manage' AND p.active=1
 WHERE r.role_code='PLATFORM_ADMIN' AND r.active=1 AND r.deleted=0
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
SQL
        [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_user_role u JOIN auth_role r ON r.id=u.role_id JOIN auth_role_permission p ON p.role_id=r.id WHERE u.user_id=101 AND r.role_code='PLATFORM_ADMIN' AND p.permission_code='auth.business-identity.manage'")" == 1 ]]
    fi
    sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 13,permission_code FROM auth_permission WHERE active=1 AND permission_code IN
 ('customer.follow.read.own','customer.follow.write.own','customer.entrust.read.own','customer.entrust.write.own',
  'customer.favorite.read.own','customer.favorite.write.own','customer.inquiry.read.own','customer.inquiry.write.own',
  'marketing.content.create.own','marketing.content.read.own','marketing.content.review.own',
  'marketing.campaign.prepare','marketing.campaign.read','marketing.campaign.publish')
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
SQL
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE role_id=13 AND (permission_code LIKE '%.all' OR permission_code LIKE 'auth.%')")" == 0 ]]
    # 旧 Campaign 的隔离队列仅写 SIMULATED 回执和 outbox，不启动派发、MQ、外部账号或代理。
    sale_mysql_root bk_marketing -e "INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active,default_account)
      VALUES(9881,'DOUYIN','ucid45-disposable-only','marketing.campaign.publish','SIMULATED',1,0)"
}
ucid45_artifacts(){
    local checkout application module cand previous
    checkout="$(realpath "${BK_UCID45_COMPAT_SOURCE:?请指定已验的兼容源码及制品}")"
    [[ "$checkout" != "$root" && "$(git -C "$checkout" rev-parse HEAD)" == 86459e6e31dbefa6b48500ba4899b53f66f75c6a ]]
    git -C "$checkout" diff --quiet HEAD --
    declare -gA ucid45_module=([customer]=customer-service [listing]=listing-master-service [marketing]=marketing-content-service)
    declare -gA ucid45_old=()
    declare -gA ucid45_sha=([customer]="${BK_UCID45_COMPAT_CUSTOMER_SHA256:?}" [listing]="${BK_UCID45_COMPAT_LISTING_SHA256:?}" [marketing]="${BK_UCID45_COMPAT_MARKETING_SHA256:?}")
    for application in customer listing marketing; do
        module="${ucid45_module[$application]}"
        cand="$root/$module/target/$module-1.0.0-SNAPSHOT.jar"
        previous="$checkout/$module/target/$module-1.0.0-SNAPSHOT.jar"
        [[ -f "$cand" && -f "$previous" && "${ucid45_sha[$application]}" =~ ^[a-f0-9]{64}$ ]]
        printf '%s  %s\n' "${ucid45_sha[$application]}" "$previous" | sha256sum --check --status
        ! cmp -s "$cand" "$previous"
        ucid45_old["$application"]="$previous"
        printf 'UCID45_COMPATIBLE_ARTIFACT_PINNED %s %s\n' "$application" "${ucid45_sha[$application]}"
    done
}
ucid45_switch_old(){
    local name="$1" mode="$2" part module="${ucid45_module[$1]}" swaps=0 db_swaps=0
    local -n source="packaged_${name}_argv"
    local -a cmd=()
    for part in "${source[@]}"; do
        if [[ "$part" == "$root/$module/target/$module-1.0.0-SNAPSHOT.jar" ]]; then
            part="${ucid45_old[$name]}"; swaps=$((swaps+1))
        fi
        if [[ "$mode" == readonly && "$part" == "--spring.config.additional-location=file:$w/$name-db.yaml" ]]; then
            part="--spring.config.additional-location=file:$w/$name-ucid-reader.yaml"; db_swaps=$((db_swaps+1))
        fi
        cmd+=("$part")
    done
    [[ "$swaps" == 1 && ( "$mode" == original || "$db_swaps" == 1 ) ]]
    "${cmd[@]}" > "$logs/$name$app_stage.log" 2>&1 & app_pids["$name"]=$!
    wait_frontend_mq_app_rpc "$name"
}
ucid45_db_users(){
    local app role db pw denied
    for app in customer listing marketing; do
        role="bk_sale_${app}_reader"; db="bk_$app"
        case "$app" in
            customer) pw="$customer_read_pw";;
            listing) pw="$listing_read_pw";;
            marketing) pw="$marketing_read_pw";role=bk_sale_reader;;
        esac
        # 支持 GET 的当前加锁读取，权限仍限自己库，原业务写权限不赋给兼容旧进程。
        sale_mysql_root -e "GRANT LOCK TABLES ON $db.* TO '$role'@'127.0.0.1'"
        printf 'spring:\n  datasource:\n    username: %s\n    password: %s\n    driver-class-name: com.mysql.cj.jdbc.Driver\n' "$role" "$pw" > "$w/$app-ucid-reader.yaml"
        local one
        case "$app" in customer) one=customer_profile;; listing) one=listing_info;; marketing) one=marketing_content;; esac
        "${mysql_env[@]}" MYSQL_PWD="$pw" "$mysql_base/bin/mysql" --no-defaults --protocol=TCP --host=127.0.0.1 \
            --port="$mysql_port" --user="$role" --batch "$db" -e "START TRANSACTION; SELECT id FROM $one LIMIT 1 FOR UPDATE; ROLLBACK;" >/dev/null
        if denied=$("${mysql_env[@]}" MYSQL_PWD="$pw" "$mysql_base/bin/mysql" --no-defaults --protocol=TCP --host=127.0.0.1 \
             --port="$mysql_port" --user="$role" --batch "$db" -e "UPDATE $one SET owner_user_id=owner_user_id WHERE id=0" 2>&1); then
            return 1
        fi
        [[ "$denied" == *"ERROR 1142"* && "$denied" == *"UPDATE command denied"* ]] || return 1
    done
    echo UCID45_REAL_COMPATIBLE_THREE_SCHEMA_LOCKED_READS_AND_SQL_WRITE_DENIAL_OK
}
ucid45_seed_readonly_entrust_history(){
    local owner listing
    read -r owner listing < <(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); out=[d["owner"],d["sale"]]; assert all(type(a) is int and a>0 for a in out); print(*out)' "$w/ucid-cutover-data")
    [[ "$owner" =~ ^[1-9][0-9]*$ && "$listing" =~ ^[1-9][0-9]*$ ]]
    # 只导入一条标明合成的历史委托用于回退读取；不把未闭环的真实新写入口当作已通过。
    sale_mysql_root -e "INSERT INTO bk_customer.owner_entrust_record(id,customer_id,listing_id,contract_no,entrust_start_date,entrust_end_date,reminder_days,status,remark)
        SELECT 9882,p.id,l.id,'UCID45-SYNTHETIC-HISTORICAL',UTC_DATE(),DATE_ADD(UTC_DATE(),INTERVAL 45 DAY),7,'ACTIVE','隔离合成旧委托，只验读取'
        FROM bk_customer.customer_profile p JOIN bk_listing.listing_info l ON l.owner_customer_id=p.id
        WHERE p.id=$owner AND p.profile_type='OWNER' AND p.deleted=0 AND p.owner_user_id=103 AND p.broker_id=401
          AND l.id=$listing AND l.owner_user_id=103 AND l.broker_id=401 AND l.status='ON_SALE'"
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM owner_entrust_record WHERE id=9882 AND customer_id=$owner AND listing_id=$listing")" == 1 ]]
    python3 -c 'import json,sys; from pathlib import Path; p=Path(sys.argv[1]); d=json.loads(p.read_text()); assert "entrust" not in d; d["entrust"]=9882; p.write_text(json.dumps(d))' "$w/ucid-cutover-data"
}
ucid45_fixture_rows(){
    python3 - "$w/ucid-cutover-data" <<'PY'
import json,sys
x=json.load(open(sys.argv[1]))
keys=('buyer','follow','inquiry','private','marketing','unknownCustomer','unknownListing','unknownMarketing')
v=[x[k] for k in keys]
assert all(type(n) is int and n>0 for n in v)
print(*v)
PY
}
ucid45_apply_owner_history(){
    local buyer follow inquiry l m uc ul um witness
    read -r buyer follow inquiry l m uc ul um < <(ucid45_fixture_rows)
    [[ "$buyer" =~ ^[0-9]+$ && "$follow" =~ ^[0-9]+$ && "$inquiry" =~ ^[0-9]+$ && "$l" =~ ^[0-9]+$ &&
       "$m" =~ ^[0-9]+$ && "$uc" =~ ^[0-9]+$ && "$ul" =~ ^[0-9]+$ && "$um" =~ ^[0-9]+$ ]]
    witness="$(sha256sum "$w/ucid-cutover-data" | cut -d' ' -f1)"
    [[ "$witness" =~ ^[a-f0-9]{64}$ ]]
    [[ "$(sale_mysql_root -e "SELECT CONCAT_WS(':',
        (SELECT COUNT(*) FROM bk_customer.customer_profile WHERE id IN($buyer,$uc) AND owner_user_id=103 AND broker_id=401),
        (SELECT COUNT(*) FROM bk_customer.customer_follow_record WHERE id=$follow AND customer_id=$buyer AND owner_user_id=103 AND broker_id=401),
        (SELECT COUNT(*) FROM bk_customer.customer_listing_inquiry WHERE id=$inquiry AND customer_id=$buyer AND owner_user_id=103 AND broker_id=401),
        (SELECT COUNT(*) FROM bk_listing.listing_info WHERE id IN($l,$ul) AND owner_user_id=103 AND broker_id=401),
        (SELECT COUNT(*) FROM bk_marketing.marketing_content WHERE id IN($m,$um) AND owner_user_id=103 AND owner_broker_id=401),
        (SELECT COUNT(*) FROM bk_auth.auth_user_business_identity WHERE identity_type='BROKER' AND identity_id IN(7441,9771)))")" == 2:1:1:2:2:0 ]]
    # 只有此新隔离库且精确新建的合成行，还原历史缺值形状；真实旧目标/数据不修改。
    sale_mysql_root <<SQL
START TRANSACTION;
UPDATE bk_customer.customer_profile SET owner_user_id=NULL WHERE id=$buyer AND owner_user_id=103 AND broker_id=401;
UPDATE bk_customer.customer_follow_record SET owner_user_id=NULL WHERE id=$follow AND owner_user_id=103 AND broker_id=401;
UPDATE bk_customer.customer_listing_inquiry SET owner_user_id=NULL WHERE id=$inquiry AND owner_user_id=103 AND broker_id=401;
UPDATE bk_listing.listing_info SET owner_user_id=NULL WHERE id=$l AND owner_user_id=103 AND broker_id=401;
UPDATE bk_marketing.marketing_content SET owner_user_id=NULL WHERE id=$m AND owner_user_id=103 AND owner_broker_id=401;
UPDATE bk_customer.customer_profile SET owner_user_id=NULL,broker_id=9771 WHERE id=$uc AND owner_user_id=103 AND broker_id=401;
UPDATE bk_listing.listing_info SET owner_user_id=NULL,broker_id=9771 WHERE id=$ul AND owner_user_id=103 AND broker_id=401;
UPDATE bk_marketing.marketing_content SET owner_user_id=NULL,owner_broker_id=9771 WHERE id=$um AND owner_user_id=103 AND owner_broker_id=401;
INSERT INTO bk_customer.customer_owner_migration_ledger(record_type,record_id,legacy_broker_id,candidate_user_id,evidence_reference,status,verified_by_user_id,verified_at)
 VALUES('PROFILE',$buyer,401,103,'synthetic-api-sha256:$witness','VERIFIED',102,UTC_TIMESTAMP()),
       ('FOLLOW',$follow,401,103,'synthetic-api-sha256:$witness','VERIFIED',102,UTC_TIMESTAMP()),
       ('INQUIRY',$inquiry,401,103,'synthetic-api-sha256:$witness','VERIFIED',102,UTC_TIMESTAMP());
INSERT INTO bk_listing.listing_owner_migration_ledger(record_type,record_id,legacy_broker_id,candidate_user_id,evidence_reference,status,verified_by_user_id,verified_at)
 VALUES('LISTING',$l,401,103,'synthetic-api-sha256:$witness','VERIFIED',102,UTC_TIMESTAMP());
INSERT INTO bk_marketing.marketing_owner_migration_ledger(record_type,record_id,legacy_broker_id,candidate_user_id,evidence_reference,status,verified_by_user_id,verified_at)
 VALUES('CONTENT',$m,401,103,'synthetic-api-sha256:$witness','VERIFIED',102,UTC_TIMESTAMP());
COMMIT;
SQL
    sale_mysql_root < "$root/scripts/migrations/report-user-owner-state.sql" > "$logs/ucid45-owner-before.tsv"
    sale_mysql_root < "$root/scripts/migrations/apply-user-owner-ledger.sql"
    sale_mysql_root < "$root/scripts/migrations/report-user-owner-state.sql" > "$logs/ucid45-owner-after.tsv"
    sale_mysql_root < "$root/scripts/migrations/rollback-user-owner-ledger.sql" > "$w/ucid45-before-map.tsv"
    [[ "$(grep -c $'\tALIGNED_RETAIN_OWNER$' "$w/ucid45-before-map.tsv")" == 5 ]]
    ucid45_physical_rows > "$w/ucid45-after-apply.tsv"
    sale_mysql_root < "$root/scripts/migrations/apply-user-owner-ledger.sql"
    diff -q "$w/ucid45-after-apply.tsv" <(ucid45_physical_rows)
    [[ "$(sale_mysql_root -e "SELECT CONCAT_WS(':',
        (SELECT COUNT(*) FROM bk_customer.customer_profile WHERE id=$uc AND owner_user_id IS NULL AND broker_id=9771),
        (SELECT COUNT(*) FROM bk_listing.listing_info WHERE id=$ul AND owner_user_id IS NULL AND broker_id=9771),
        (SELECT COUNT(*) FROM bk_marketing.marketing_content WHERE id=$um AND owner_user_id IS NULL AND owner_broker_id=9771))")" == 1:1:1 ]]
    echo UCID45_NATIVE_OWNER_BACKFILL_FIVE_PROVED_ROWS_THREE_UNMAPPED_EXCLUDED_REPEAT_NO_WRITE_OK
}
ucid45_physical_rows(){
    sale_mysql_root -e "
       SELECT 'profile',id,owner_user_id,broker_id,profile_type,deleted FROM bk_customer.customer_profile ORDER BY id;
       SELECT 'follow',id,customer_id,owner_user_id,broker_id,inquiry_id FROM bk_customer.customer_follow_record ORDER BY id;
       SELECT 'inquiry',id,customer_id,owner_user_id,broker_id,listing_id,validation_state,status FROM bk_customer.customer_listing_inquiry ORDER BY id;
       SELECT 'favorite',id,customer_id,listing_id FROM bk_customer.customer_favorite_listing ORDER BY id;
       SELECT 'entrust',id,customer_id,listing_id,contract_no,entrust_start_date,entrust_end_date,
              reminder_days,status,remark,created_at,updated_at,deleted
         FROM bk_customer.owner_entrust_record ORDER BY id;
       SELECT 'listing',id,owner_user_id,broker_id,owner_customer_id,version,status FROM bk_listing.listing_info ORDER BY id;
       SELECT 'content',id,owner_user_id,owner_broker_id,listing_id,version_no,audit_status,status FROM bk_marketing.marketing_content ORDER BY id;
       SELECT 'plan',plan_id,owner_user_id,content_id,plan_version,snapshot_hash,status FROM bk_marketing.marketing_campaign_plan ORDER BY plan_id;
       SELECT 'confirm',owner_user_id,request_id,plan_id,receipt_id,body_hash,created_at FROM bk_marketing.marketing_campaign_publish_request ORDER BY owner_user_id,request_id;
       SELECT 'receipt',receipt_id,plan_id,request_id,status,data_mode,created_at,updated_at FROM bk_marketing.marketing_campaign_publish_receipt ORDER BY receipt_id;
       SELECT 'attempt',attempt_id,receipt_id,plan_id,target_index,platform,account_id,status,data_mode,attempt_version,external_publish_id,created_at,updated_at
        FROM bk_marketing.marketing_campaign_publish_attempt ORDER BY attempt_id;
       SELECT 'outbox',event_id,attempt_id,state,lease_token,lease_until,retry_count,next_attempt_at,completed_at,created_at,updated_at
        FROM bk_marketing.marketing_campaign_outbox ORDER BY event_id;
       SELECT 'customer-ledger',record_type,record_id,legacy_broker_id,candidate_user_id,evidence_reference,status,verified_by_user_id,verified_at,applied_at
        FROM bk_customer.customer_owner_migration_ledger ORDER BY record_type,record_id;
       SELECT 'listing-ledger',record_type,record_id,legacy_broker_id,candidate_user_id,evidence_reference,status,verified_by_user_id,verified_at,applied_at
        FROM bk_listing.listing_owner_migration_ledger ORDER BY record_type,record_id;
       SELECT 'marketing-ledger',record_type,record_id,legacy_broker_id,candidate_user_id,evidence_reference,status,verified_by_user_id,verified_at,applied_at
        FROM bk_marketing.marketing_owner_migration_ledger ORDER BY record_type,record_id;
       SELECT 'auth',user_id,identity_type,identity_id FROM bk_auth.auth_user_business_identity ORDER BY user_id,identity_type;
       SELECT 'auth-history',subject_user_id,event_id,operator_user_id,broker_before,broker_after,revision_before,revision_after
        FROM bk_auth.auth_broker_identity_history ORDER BY event_id;
       SELECT 'counts',(SELECT COUNT(*) FROM bk_marketing.marketing_publication_delivery_attempt),
          (SELECT COUNT(*) FROM bk_marketing.marketing_v2_publication_queue_attempt),
          (SELECT COUNT(*) FROM bk_marketing.marketing_campaign_publish_attempt);"
}
ucid45_role_auth_args(){
    local chosen="$1" runtime="$2" part jars=0 profiles=0
    ucid45_role_argv=()
    for part in "${packaged_auth_argv[@]}"; do
        if [[ "$part" == "$ucid45_auth_original" || "$part" == "$ucid45_auth_candidate" ]]; then
            part="$chosen"; jars=$((jars+1))
        elif [[ "$runtime" == offline && "$part" == --spring.profiles.active=* ]]; then
            part="$part,auth-role-cutover-offline"; profiles=$((profiles+1))
        fi
        ucid45_role_argv+=("$part")
    done
    [[ "$jars" == 1 && ( "$runtime" != offline || "$profiles" == 1 ) ]]
    if [[ "$runtime" == offline ]]; then
        ucid45_role_argv+=(--spring.main.web-application-type=none --dubbo.provider.export=false
            --dubbo.registry.address=N/A --dubbo.application.qos-enable=false
            --spring.cloud.nacos.discovery.enabled=false --spring.cloud.nacos.config.enabled=false
            --spring.cloud.nacos.config.import-check.enabled=false --spring.cloud.service-registry.auto-registration.enabled=false)
    fi
}
ucid45_role_wait_authority(){
    local attempt
    # TCP 可由其他 RPC 先打开；必须看到本阶段 Auth 自己发布确切签名入口。
    wait_frontend_mq_app_rpc auth
    for attempt in $(seq 1 30); do
        kill -0 "${app_pids[auth]}" 2>/dev/null || return 1
        if grep -Fq "Export dubbo service com.bkanent.common.authz.AuthAuthorizationRpcService to url dubbo://[::1]:$authrpc/com.bkanent.common.authz.AuthAuthorizationRpcService?" "$logs/auth$app_stage.log" &&
            grep -Fq 'Started AuthServiceApplication' "$logs/auth$app_stage.log"; then
            printf 'UCID45_NATIVE_AUTHZ_SIGNING_PROVIDER_READY %s\n' "$app_stage"
            return 0
        fi
        sleep .5
    done
    printf 'UCID45_NATIVE_AUTHZ_SIGNING_PROVIDER_NOT_READY %s\n' "$app_stage" >&2
    return 1
}
ucid45_role_launch_auth(){
    local chosen="$1"
    ucid45_role_auth_args "$chosen" normal
    packaged_auth_argv=("${ucid45_role_argv[@]}")
    launch_packaged_app auth
    ucid45_role_wait_authority
    # 每次换 Auth 都用相同的 Gateway 制品重建消费端目录；不把 503 当权限结果，也不重试业务。
    launch_packaged_app gateway
    wait_frontend_mq_app_rpc gateway
}
ucid45_role_cutover(){
    local rc args_stage
    [[ "$(sale_mysql_root bk_auth -e 'SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1')" == 0 ]]
    # 从隔离旧库取全部旧标记有效账号，不用离线计划报告作为身份依据，也不读取凭据。
    sale_mysql_root bk_auth -e "SELECT id,username,tenant_code FROM user_account
       WHERE business_admin=1 AND deleted=0 AND account_status='ACTIVE' ORDER BY id" > "$w/ucid-role-legacy-inventory.tsv"
    python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" capture
    stop_packaged_apps gateway auth
    ucid45_role_auth_args "$ucid45_auth_candidate" normal
    # 未迁移的新正式制品必须在同一真实 DB 拒启，不能从历史管理员标记发出任何业务授权。
    if timeout 75s "${ucid45_role_argv[@]}" </dev/null >"$logs/auth-ucid-role-dirty-start.log" 2>&1; then return 1; else rc=$?; fi
    [[ "$rc" != 124 && "$rc" != 137 ]] || return 1
    grep -q 'AUTH_ROLE_CUTOVER_REQUIRED' "$logs/auth-ucid-role-dirty-start.log" || return 1
    echo UCID45_STRICT_AUTH_BINARY_REJECTS_REAL_POLICY_ZERO_WITHOUT_SERVING_OK
    ucid45_role_auth_args "$ucid45_auth_candidate" offline
    local before
    before="$(sale_mysql_root bk_auth -e "SELECT CONCAT_WS(':',
      (SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      (SELECT COUNT(*) FROM auth_authorization_outbox),
      (SELECT COUNT(*) FROM auth_authorization_audit),
      (SELECT SUM(permission_revision) FROM auth_user_authorization_state))")"
    python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" plan-input |
        timeout 75s "${ucid45_role_argv[@]}" >"$w/ucid-role-plan.log" 2>&1
    [[ "$before" == "$(sale_mysql_root bk_auth -e "SELECT CONCAT_WS(':',
      (SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      (SELECT COUNT(*) FROM auth_authorization_outbox),
      (SELECT COUNT(*) FROM auth_authorization_audit),
      (SELECT SUM(permission_revision) FROM auth_user_authorization_state))")" ]]
    if python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" reject-input |
        timeout 75s "${ucid45_role_argv[@]}" >"$logs/auth-ucid-role-unauthorized.log" 2>&1; then return 1; else rc=$?; fi
    [[ "$rc" != 124 && "$rc" != 137 ]] || return 1
    grep -q 'AUTH_ROLE_CUTOVER_REJECTED_403' "$logs/auth-ucid-role-unauthorized.log" || return 1
    if python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" revoked-input |
        timeout 75s "${ucid45_role_argv[@]}" >"$logs/auth-ucid-role-revoked.log" 2>&1; then return 1; else rc=$?; fi
    [[ "$rc" != 124 && "$rc" != 137 ]] || return 1
    grep -q 'AUTH_ROLE_CUTOVER_REJECTED_401' "$logs/auth-ucid-role-revoked.log" || return 1
    [[ "$before" == "$(sale_mysql_root bk_auth -e "SELECT CONCAT_WS(':',
      (SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      (SELECT COUNT(*) FROM auth_authorization_outbox),
      (SELECT COUNT(*) FROM auth_authorization_audit),
      (SELECT SUM(permission_revision) FROM auth_user_authorization_state))")" ]]
    # 仅在唯一 disposable 试点明确选用旧有效非专项权限；不将目录权限当账号全权。
    python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" apply-input |
        timeout 75s "${ucid45_role_argv[@]}" >"$w/ucid-role-apply.log" 2>&1
    if grep -Eq 'Export dubbo service|Tomcat started on port|Netty started on port' "$w/ucid-role-apply.log"; then return 1; fi
    python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" applied
    [[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT_WS(':',
      (SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      (SELECT COUNT(*) FROM user_account WHERE business_admin=1 AND deleted=0 AND account_status='ACTIVE'),
      (SELECT COUNT(*) FROM auth_authorization_audit a JOIN auth_authorization_outbox o ON o.event_id=a.event_id
       WHERE a.action='AUTHZ_ROLE_ONLY_MODE_ENABLED' AND o.reason='AUTHZ_ROLE_ONLY_MODE_ENABLED'),
      (SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id JOIN auth_role_permission p ON p.role_id=r.id
       WHERE g.active=1 AND g.valid_from IS NULL AND g.valid_until IS NULL
         AND r.role_code='PLATFORM_ADMIN' AND p.permission_code='auth.business-identity.manage'),
      (SELECT COUNT(*) FROM auth_role_permission p JOIN auth_role r ON r.id=p.role_id WHERE r.role_code='PLATFORM_ADMIN'
       AND p.permission_code IN ('marketing.campaign.rights.review','marketing.campaign.publish.manage',
        'marketing.campaign.channel.bind','listing.signing.collaboration.invite')))")" == 1:0:1:2:0 ]]
    diff -q "$w/ucid-role-legacy-inventory.tsv" <(sale_mysql_root bk_auth -e "SELECT u.id,u.username,u.tenant_code
        FROM user_account u JOIN auth_user_role g ON g.user_id=u.id JOIN auth_role r ON r.id=g.role_id
        WHERE u.deleted=0 AND u.account_status='ACTIVE' AND g.active=1
          AND g.valid_from IS NULL AND g.valid_until IS NULL AND r.role_code='PLATFORM_ADMIN'
          AND r.active=1 AND r.deleted=0 ORDER BY u.id")
    # 独立合成旧账号残留标记，确证新版及回退版都忽略它；不授予任何角色或权限。
    sale_mysql_root bk_auth -e "UPDATE user_account SET business_admin=1 WHERE id=104 AND username='pilot-other' AND business_admin=0"
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM user_account WHERE id=104 AND business_admin=1")" == 1 ]]
    app_stage=-ucid-role-strict
    ucid45_role_launch_auth "$ucid45_auth_candidate"
    python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" strict
}
verify_ucid45_cutover(){
    [[ "$mode" == --source-only && "$case_mq" == false && -z "$namesrv" && -z "$topic" ]]
    : > "$w/ucid-cutover-isolated"
    ucid45_artifacts
    local app
    # Auth/Gateway 与非归属域制品保持同一真实签发链；原阶段只从旧三域制品写和读。
    stop_packaged_apps customer listing marketing
    app_stage=-ucid-original
    for app in customer listing marketing; do ucid45_switch_old "$app" original; done
    python3 "$p/packaged-ucid45-cutover.py" "$gwport" "$w" original
    ucid45_seed_readonly_entrust_history
    python3 "$p/packaged-ucid45-cutover.py" "$gwport" "$w" original-history
    sale_mysql_root -e "SELECT * FROM bk_customer.owner_entrust_record WHERE id=9882" > "$w/ucid-original-entrust.tsv"
    stop_packaged_apps customer listing marketing
    ucid45_apply_owner_history
    if [[ "${ucid45_pure_role:-0}" == 1 ]]; then ucid45_role_cutover; fi
    app_stage=-ucid-candidate
    for app in customer listing marketing; do launch_packaged_app "$app"; wait_frontend_mq_app_rpc "$app"; done
    python3 "$p/packaged-ucid45-cutover.py" "$gwport" "$w" candidate
    local before_owner source_listing bound bound_owner unbound
    read -r before_owner source_listing bound bound_owner unbound < <(python3 - "$w/ucid-cutover-data" <<'PY'
import json,sys
d=json.load(open(sys.argv[1]))
a=[d["owner"],d["sale"],d["nativeEntrust"]["id"],d["nativeUnboundEntrust"]["customerId"],d["nativeUnboundEntrust"]["id"]]
assert all(type(n) is int and n>0 for n in a)
print(*a)
PY
)
    [[ "$before_owner" =~ ^[1-9][0-9]*$ && "$source_listing" =~ ^[1-9][0-9]*$ && "$bound" =~ ^[1-9][0-9]*$ &&
       "$bound_owner" =~ ^[1-9][0-9]*$ && "$unbound" =~ ^[1-9][0-9]*$ ]]
    diff -q "$w/ucid-original-entrust.tsv" <(sale_mysql_root -e "SELECT * FROM bk_customer.owner_entrust_record WHERE id=9882")
    [[ "$(sale_mysql_root -e "SELECT CONCAT_WS(':',
        (SELECT COUNT(*) FROM bk_customer.owner_entrust_record),
        (SELECT COUNT(*) FROM bk_customer.owner_entrust_record e JOIN bk_customer.customer_profile p ON p.id=e.customer_id
         JOIN bk_listing.listing_info l ON l.id=e.listing_id AND l.owner_customer_id=p.id AND l.owner_user_id=p.owner_user_id
         WHERE e.id=$bound AND e.customer_id=$before_owner AND e.listing_id=$source_listing AND e.deleted=0
           AND p.owner_user_id=103 AND p.broker_id=401 AND l.broker_id=401 AND e.contract_no='UCID45-REAL-UNBOUND'),
        (SELECT COUNT(*) FROM bk_customer.owner_entrust_record WHERE id=$unbound AND customer_id=$bound_owner
           AND listing_id IS NULL AND deleted=0 AND contract_no='UCID45-REAL-OTHER-OWNER'))")" == 3:1:1 ]]
    echo UCID45_NATIVE_ENTRUST_BOUND_UNBOUND_AND_ORIGINAL_BYTES_EXACT_OK
    sale_mysql_root < "$root/scripts/migrations/rollback-user-owner-ledger.sql" > "$w/ucid45-after-map.tsv"
    [[ "$(grep -c $'\tMAPPING_CHANGED$' "$w/ucid45-after-map.tsv")" == 5 ]]
    ucid45_physical_rows > "$w/ucid45-candidate-final.tsv"
    # 真实旧协议的本地受理必须只有这一个原尝试，且未获得派发、外部编号或第二条队列记录。
    [[ "$(sale_mysql_root -e "SELECT CONCAT_WS(':',(SELECT COUNT(*) FROM bk_marketing.marketing_publication_delivery_attempt),
        (SELECT COUNT(*) FROM bk_marketing.marketing_v2_publication_queue_attempt),
        (SELECT COUNT(*) FROM bk_marketing.marketing_campaign_publish_attempt),
        (SELECT COUNT(*) FROM bk_marketing.marketing_campaign_outbox),
        (SELECT COUNT(*) FROM bk_marketing.marketing_campaign_publish_request r
           JOIN bk_marketing.marketing_campaign_publish_receipt t ON t.receipt_id=r.receipt_id
             AND t.plan_id=r.plan_id AND t.request_id=r.request_id
           JOIN bk_marketing.marketing_campaign_publish_attempt a ON a.receipt_id=t.receipt_id AND a.plan_id=t.plan_id
           JOIN bk_marketing.marketing_campaign_outbox o ON o.attempt_id=a.attempt_id
           WHERE r.owner_user_id=103 AND r.request_id='ucid-original-confirm'
             AND t.data_mode='SIMULATED' AND t.status='ACCEPTED' AND a.data_mode='SIMULATED' AND a.status='ACCEPTED'
             AND a.external_publish_id IS NULL AND o.state='PENDING' AND o.retry_count=0
             AND o.lease_token IS NULL AND o.lease_until IS NULL AND o.completed_at IS NULL))")" == 0:0:1:1:1 ]]
    stop_packaged_apps customer listing marketing
    ucid45_db_users
    app_stage=-ucid-rollback
    if [[ "${ucid45_pure_role:-0}" == 1 ]]; then
        stop_packaged_apps gateway auth
        [[ "$(sale_mysql_root bk_auth -e 'SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1')" == 1 ]]
        ucid45_role_launch_auth "$ucid45_auth_original"
        python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" rollback
    fi
    for app in customer listing marketing; do ucid45_switch_old "$app" readonly; done
    python3 "$p/packaged-ucid45-cutover.py" "$gwport" "$w" rollback
    diff -q "$w/ucid45-candidate-final.tsv" <(ucid45_physical_rows)
    stop_packaged_apps customer listing marketing
    app_stage=-ucid-restored
    if [[ "${ucid45_pure_role:-0}" == 1 ]]; then
        stop_packaged_apps gateway auth
        ucid45_role_launch_auth "$ucid45_auth_candidate"
        python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" restored
    fi
    for app in customer listing marketing; do launch_packaged_app "$app"; wait_frontend_mq_app_rpc "$app"; done
    python3 "$p/packaged-ucid45-cutover.py" "$gwport" "$w" restored
    diff -q "$w/ucid45-candidate-final.tsv" <(ucid45_physical_rows)
    stop_packaged_apps
    kill "$redis_pid"; wait "$redis_pid" || true; redis_pid=''
    restart_sale_mysql
    start_sale_redis cold
    app_stage=-ucid-cold
    for app in auth customer listing marketing memory agent gateway; do
        launch_packaged_app "$app"
        if [[ "$app" == auth && "${ucid45_pure_role:-0}" == 1 ]]; then
            ucid45_role_wait_authority
        else
            wait_frontend_mq_app_rpc "$app"
        fi
    done
    python3 "$p/packaged-ucid45-cutover.py" "$gwport" "$w" cold
    if [[ "${ucid45_pure_role:-0}" == 1 ]]; then
        python3 "$p/packaged-ucid45-role-cutover.py" "$gwport" "$w" cold
        [[ "$(sale_mysql_root bk_auth -e 'SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1')" == 1 ]]
    fi
    diff -q "$w/ucid45-candidate-final.tsv" <(ucid45_physical_rows)
    diff -q "$w/ucid45-after-map.tsv" <(sale_mysql_root < "$root/scripts/migrations/rollback-user-owner-ledger.sql")
    echo UCID45_NATIVE_ORIGINAL_CANDIDATE_COMPATIBLE_ROLLBACK_RESTORED_COLD_EXACT_UCID_NO_EXTERNAL_NO_REAL_SHIP_OK
}
