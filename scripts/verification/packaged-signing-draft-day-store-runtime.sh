# 父运行器只启动四个新回环服务；此处只用本轮独立 SQL、Auth 与 Customer 夹具。
verify_signing_draft_day_store() {
    draft_stage() { python3 "$p/packaged-signing-draft-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"; }
    office_stage() { python3 "$p/packaged-registration-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"; }
    ledger() {
        sale_mysql_root bk_listing -e 'SELECT CONCAT_WS(":",d.request_id,o.business_date,o.listing_version,o.actor_user_id,o.attributed_store_business_id,o.current_store_business_id,o.attributed_mapping_version,o.current_mapping_version) FROM listing_signing_draft_day_store_origin o JOIN listing_signing_draft d ON d.draft_id=o.draft_id ORDER BY d.request_id'
    }
    unchanged() {
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_draft')" == "$1" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_draft_day_store_origin')" == "$2" ]]
        for table in listing_signing_registration listing_signing_primary_hold listing_transfer_submission listing_transfer_completion listing_registration_day_store_origin listing_signing_collaboration; do
            [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM $table")" == 0 ]]
        done
    }
    restart_draft_listing() {
        for service in listing gateway; do
            launch_packaged_app "$service"
            wait_frontend_mq_app_rpc "$service"
        done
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
    (70007,'CUSTOMER','新店同人买方','00000000007',403,105,0);
SQL
    local fixture="$w/day-store-auth-fixture"
    mkdir "$fixture"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/lib/BOOT-INF/classes:$cp" -d "$fixture" "$p/fixtures/PackagedRegistrationDayDirectory.java"
    "${java_env[@]}" BK_SALE_AUTH_APP_PW="$auth_app_pw" "$java_bin" -cp "$fixture:$w/lib/BOOT-INF/classes:$cp" \
        com.bkanent.auth.authorization.PackagedRegistrationDayDirectory "$db" | tee -a "$logs/result.log"

    local day
    day="$(TZ=Asia/Shanghai date +%F)"
    office_stage open
    draft_stage prepare
    draft_stage legacy
    unchanged 1 0
    stop_packaged_apps gateway listing
    sed -i '/^  signing-draft-day-store:/,+1 s/enabled: false/enabled: true/' "$w/listing.yml"
    restart_draft_listing
    draft_stage legacy-replay
    unchanged 1 0
    draft_stage before
    [[ "$(ledger)" == "fixture-single-draft-before:$day:1:103:1881:1881:1:1" ]]
    office_stage move
    draft_stage after
    draft_stage next
    draft_stage same-replay
    draft_stage changed
    draft_stage wrong-version
    draft_stage foreign
    draft_stage foreign-customer
    unchanged 4 3
    local expected="fixture-single-draft-after:$day:1:103:1881:1882:1:1"$'\n'"fixture-single-draft-before:$day:1:103:1881:1881:1:1"$'\n'"fixture-single-draft-next:$day:1:105:1882:1882:1:1"
    [[ "$(ledger)" == "$expected" ]]

    # 使用确实受信的旧挂牌服务密钥发草稿证明，Auth 不允许用途借用。
    stop_packaged_apps gateway listing
    cp "$w/listing.yml" "$w/listing-draft-enabled.yml"
    sed -i 's/auth-key-id: listing-draft-day-rehearsal/auth-key-id: listing-day-registration-rehearsal/;s,/listing-draft-day-store.pem,/listing-day-store.pem,' "$w/listing.yml"
    restart_draft_listing
    draft_stage old-purpose
    unchanged 4 3
    stop_packaged_apps
    mv "$w/listing-draft-enabled.yml" "$w/listing.yml"
    restart_sale_mysql
    [[ "$(ledger)" == "$expected" ]]
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    draft_stage cold
    draft_stage legacy-replay
    unchanged 4 3
    [[ "$(ledger)" == "$expected" ]]
    echo SIGNING_DRAFT_DAY_TRUE_DUBBO_2330_COLD_ZERO_SUBMISSION_OK | tee -a "$logs/result.log"
}
