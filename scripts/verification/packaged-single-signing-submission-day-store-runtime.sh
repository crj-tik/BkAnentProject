# 同一合成 Gateway/Auth/Listing/Customer 与原生 MySQL 封闭验收。
verify_single_signing_submission_day_store() {
    single_stage() { python3 "$p/packaged-single-signing-submission-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"; }
    office_stage() { python3 "$p/packaged-registration-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"; }
    restart_listing() {
        for service in listing gateway; do
            launch_packaged_app "$service"
            wait_frontend_mq_app_rpc "$service"
        done
    }
    unchanged() {
        for table in listing_signing_registration listing_signing_primary_hold; do
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM $table")" == "$1" ]]
        done
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_single_submission_day_store_origin')" == "$2" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_draft_day_store_origin')" == 4 ]]
        for table in listing_signing_approval listing_signing_collaboration listing_transfer_submission listing_transfer_completion listing_registration_day_store_origin; do
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM $table")" == 0 ]]
        done
    }
    ledger() {
        sale_mysql_root bk_listing -e 'SELECT CONCAT_WS(":",r.request_id,o.business_date,o.actor_user_id,o.listing_version,b.attributed_store_business_id,b.current_store_business_id,o.attributed_store_business_id,o.current_store_business_id,r.signing_id,h.hold_id,d.draft_id) FROM listing_signing_single_submission_day_store_origin o JOIN listing_signing_registration r ON r.signing_id=o.signing_id AND r.actor_user_id=o.actor_user_id AND r.draft_id=o.draft_id AND r.initial_hold_id=o.hold_id AND r.request_id=o.command_id AND r.registered_company_id=o.company_id AND LOWER(HEX(r.request_hash))=o.declaration_digest AND r.status="PENDING_REVIEW" JOIN listing_signing_primary_hold h ON h.signing_id=r.signing_id AND h.hold_id=o.hold_id AND h.listing_id=o.listing_id JOIN listing_signing_draft d ON d.draft_id=o.draft_id AND d.listing_id=o.listing_id AND d.listing_version=o.listing_version AND d.actor_user_id=o.actor_user_id AND d.broker_id=o.broker_id JOIN listing_signing_draft_day_store_origin b ON b.draft_id=d.draft_id AND b.operation_digest<>o.operation_digest WHERE o.party_proof_digest REGEXP "^[a-f0-9]{64}$" AND o.draft_digest REGEXP "^[a-f0-9]{64}$" ORDER BY r.request_id'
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
    (70009,'CUSTOMER','合成历史买方','00000000009',401,103,0),
    (70010,'OWNER','合成改价业主','00000000010',401,103,0),
    (70011,'CUSTOMER','合成改价买方','00000000011',401,103,0);
SQL
    local fixture="$w/transfer-auth-fixture"
    mkdir "$fixture"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/lib/BOOT-INF/classes:$cp" -d "$fixture" "$p/fixtures/PackagedRegistrationDayDirectory.java"
    "${java_env[@]}" BK_SALE_AUTH_APP_PW="$auth_app_pw" "$java_bin" -cp "$fixture:$w/lib/BOOT-INF/classes:$cp" \
        com.bkanent.auth.authorization.PackagedRegistrationDayDirectory "$db" | tee -a "$logs/result.log"
    local day expected
    day="$(TZ=Asia/Shanghai date +%F)"
    office_stage open
    single_stage prepare
    single_stage legacy
    unchanged 1 0
    office_stage move

    stop_packaged_apps gateway listing
    sed -i '/^  single-signing-submission-day-store:/,+1 s/enabled: false/enabled: true/' "$w/listing.yml"
    cp "$w/listing.yml" "$w/listing-single-submit-enabled.yml"
    # 真受信草稿密钥无正式单经纪提交用途；草稿仍是保留独立来源的真实原件。
    sed -i 's/auth-key-id: listing-single-sign-submit-rehearsal/auth-key-id: listing-draft-day-rehearsal/;s,/listing-single-sign-submit.pem,/listing-draft-day-store.pem,' "$w/listing.yml"
    restart_listing
    single_stage old-purpose
    unchanged 1 0
    stop_packaged_apps gateway listing
    mv "$w/listing-single-submit-enabled.yml" "$w/listing.yml"
    restart_listing
    single_stage legacy-replay
    single_stage foreign
    single_stage wrong-version
    unchanged 1 0
    single_stage same
    single_stage next
    single_stage same-replay
    single_stage changed
    unchanged 3 2
    expected="$(python3 - "$w/actual-single-signing-submit-fixtures.json" "$day" <<'PY'
import json
import sys
with open(sys.argv[1], encoding="utf-8") as file:
    data = json.load(file)
for key, actor, source, handling in (("next", 105, 1882, 1882), ("same", 103, 1881, 1881)):
    item = data[key]
    receipt = item["receipt"]
    print(":".join(map(str, (item["body"]["requestId"], sys.argv[2], actor, item["version"], source, handling, source,
                             1882, receipt["signingId"], receipt["holdId"], item["draft"]))))
PY
)"
    [[ "$(ledger)" == "$expected" ]]
    stop_packaged_apps
    restart_sale_mysql
    [[ "$(ledger)" == "$expected" ]]
    for svc in auth customer listing gateway; do
        launch_packaged_app "$svc"
        wait_frontend_mq_app_rpc "$svc"
    done
    single_stage cold
    single_stage legacy-replay
    unchanged 3 2
    [[ "$(ledger)" == "$expected" ]]
    echo SINGLE_SIGNING_SUBMISSION_DAY_TRUE_DUBBO_2360_COLD_NO_APPROVAL_OK | tee -a "$logs/result.log"
}
