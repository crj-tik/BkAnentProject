# 四个应用与原生数据库只使用父运行器生成的回环实例。
verify_transfer_first_day_store() {
    transfer_stage() { python3 "$p/packaged-transfer-first-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"; }
    office_stage() { python3 "$p/packaged-registration-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"; }
    restart_transfer_listing() {
        for service in listing gateway; do
            launch_packaged_app "$service"
            wait_frontend_mq_app_rpc "$service"
        done
    }
    unchanged() {
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_submission')" == "$1" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_first_day_store_origin')" == "$2" ]]
        for table in listing_transfer_return listing_transfer_termination listing_transfer_completion listing_registration_day_store_origin listing_signing_draft_day_store_origin; do
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM $table")" == 0 ]]
        done
    }
    ledger() {
        sale_mysql_root bk_listing -e 'SELECT CONCAT_WS(":",s.request_id,o.business_date,o.evidence_revision,o.actor_user_id,o.attributed_store_business_id,o.current_store_business_id,LOWER(HEX(s.content_digest))) FROM listing_transfer_first_day_store_origin o JOIN listing_transfer_submission s ON s.submission_id=o.submission_id AND s.signing_id=o.signing_id AND s.listing_id=o.listing_id AND s.approval_id=o.approval_id AND s.hold_id=o.hold_id AND s.signing_revision=o.signing_revision AND s.evidence_revision=o.evidence_revision AND LOWER(HEX(s.content_digest))=o.material_digest AND o.command_id=s.request_id AND s.actor_user_id=o.actor_user_id AND s.broker_id=o.broker_id ORDER BY s.request_id'
    }
    sale_mysql_root bk_auth <<'SQL'
DELETE FROM auth_org_membership WHERE user_id IN (103,105);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
    (881,'DAY_STORE_A','合成原店','STORE',50,1881),(882,'DAY_STORE_B','合成新店','STORE',50,1882);
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT 13,p.permission_code FROM auth_permission p WHERE p.permission_code IN
    ('listing.signing.write.own','listing.signing.precheck.own','customer.signing.identity.own','customer.identity.attest.own','customer.identity.read.own')
    AND NOT EXISTS (SELECT 1 FROM auth_role_permission r WHERE r.role_id=13 AND r.permission_code=p.permission_code);
SQL
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted) VALUES
    (70005,'OWNER','隔离新店合成业主','00000000005',403,105,0),
    (70006,'CUSTOMER','同经纪委托买方','00000000006',401,103,0),
    (70007,'CUSTOMER','新店同人买方','00000000007',403,105,0),
    (70008,'OWNER','合成历史业主','00000000008',401,103,0),
    (70009,'CUSTOMER','合成历史买方','00000000009',401,103,0);
SQL
    local fixture="$w/transfer-auth-fixture"
    mkdir "$fixture"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/lib/BOOT-INF/classes:$cp" -d "$fixture" "$p/fixtures/PackagedRegistrationDayDirectory.java"
    "${java_env[@]}" BK_SALE_AUTH_APP_PW="$auth_app_pw" "$java_bin" -cp "$fixture:$w/lib/BOOT-INF/classes:$cp" \
        com.bkanent.auth.authorization.PackagedRegistrationDayDirectory "$db" | tee -a "$logs/result.log"
    local day expected
    day="$(TZ=Asia/Shanghai date +%F)"
    office_stage open
    transfer_stage prepare
    transfer_stage legacy
    unchanged 1 0
    office_stage move

    stop_packaged_apps gateway listing
    sed -i '/^  transfer-first-day-store:/,+1 s/enabled: false/enabled: true/' "$w/listing.yml"
    cp "$w/listing.yml" "$w/listing-transfer-enabled.yml"
    # 旧挂牌密钥确实列在 Auth 信任表，但新材料专用动作不能借它。
    sed -i 's/auth-key-id: listing-transfer-first-rehearsal/auth-key-id: listing-day-registration-rehearsal/;s,/listing-transfer-first-store.pem,/listing-day-store.pem,' "$w/listing.yml"
    restart_transfer_listing
    transfer_stage old-purpose
    unchanged 1 0
    stop_packaged_apps gateway listing
    mv "$w/listing-transfer-enabled.yml" "$w/listing.yml"
    restart_transfer_listing
    transfer_stage legacy-replay
    transfer_stage foreign
    transfer_stage wrong-version
    unchanged 1 0
    transfer_stage same
    transfer_stage next
    transfer_stage same-replay
    transfer_stage changed
    unchanged 3 2
    expected="$(python3 - "$w/actual-transfer-first-fixtures.json" "$day" <<'PY'
import json
import sys
with open(sys.argv[1], encoding="utf-8") as file:
    cases = json.load(file)
for key, actor, original in (("same", 103, 1881), ("next", 105, 1882)):
    case = cases[key]
    print(f"{case['command']['requestId']}:{sys.argv[2]}:1:{actor}:{original}:1882:{case['contentDigest']}")
PY
)"
    [[ "$(ledger)" == "$expected" ]]
    stop_packaged_apps
    restart_sale_mysql
    [[ "$(ledger)" == "$expected" ]]
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    transfer_stage cold
    transfer_stage legacy-replay
    unchanged 3 2
    [[ "$(ledger)" == "$expected" ]]
    echo TRANSFER_FIRST_DAY_TRUE_DUBBO_2340_COLD_NO_COMPLETION_OK | tee -a "$logs/result.log"
}
