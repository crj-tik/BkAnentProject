# 只访问父运行器生成的四个回环服务和合成数据库。
verify_registration_day_store() {
    day_stage() {
        python3 "$p/packaged-registration-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"
    }
    ledger() {
        sale_mysql_root bk_listing -e 'SELECT CONCAT_WS(":",command_id,business_date,listing_version,actor_user_id,attributed_store_org_id,attributed_store_business_id,current_store_org_id,current_store_business_id,attributed_mapping_version,current_mapping_version) FROM listing_registration_day_store_origin ORDER BY listing_id'
    }
    no_extra() {
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_info')" == "$1" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_command_receipt')" == "$1" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_registration_day_store_origin')" == "$1" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_registration_store_origin')" == 0 ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_price_record')" == "$1" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_status_record')" == "$1" ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_rag_outbox')" == "$1" ]]
    }
    sale_mysql_root bk_auth <<'SQL'
DELETE FROM auth_org_membership WHERE user_id IN (103,105);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
    (881,'DAY_STORE_A','合成原店','STORE',50,1881),(882,'DAY_STORE_B','合成新店','STORE',50,1882),
    (883,'DAY_STORE_C','合成重叠店','STORE',50,1883);
SQL
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted)
VALUES (70005,'OWNER','隔离新店合成业主','00000000005',403,105,0);
SQL
    local fixture="$w/day-store-auth-fixture"
    mkdir "$fixture"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/lib/BOOT-INF/classes:$cp" -d "$fixture" \
        "$p/fixtures/PackagedRegistrationDayDirectory.java"
    "${java_env[@]}" BK_SALE_AUTH_APP_PW="$auth_app_pw" "$java_bin" -cp "$fixture:$w/lib/BOOT-INF/classes:$cp" \
        com.bkanent.auth.authorization.PackagedRegistrationDayDirectory "$db" | tee -a "$logs/result.log"

    local day
    day="$(TZ=Asia/Shanghai date +%F)"
    day_stage open
    # Gateway 时间精度为秒，首次命令必须确定不早于刚生效的微秒级任职。
    sleep 1
    day_stage first
    local first="fixture-day-store-first:$day:0:103:881:1881:881:1881:1:1"
    [[ "$(ledger)" == "$first" ]]
    day_stage move
    day_stage replay
    day_stage wrong-body
    no_extra 1
    [[ "$(ledger)" == "$first" ]]
    day_stage after
    day_stage next
    local expected="$first"$'\n'"fixture-day-store-new:$day:0:103:881:1881:882:1882:1:1"$'\n'"fixture-day-store-next:$day:0:105:882:1882:882:1882:1:1"
    [[ "$(ledger)" == "$expected" ]]
    no_extra 3

    # 本地证据写失败和写等待超过短票时，挂牌、回执、价格、素材和索引须整体回滚。
    sale_mysql_root bk_listing -e "ALTER TABLE listing_registration_day_store_origin ADD CONSTRAINT fixture_fail_day_store CHECK (command_id <> 'fixture-day-store-fail-write')"
    day_stage fail-write
    no_extra 3
    sale_mysql_root bk_listing -e 'CREATE TRIGGER fixture_day_store_latency BEFORE INSERT ON listing_registration_day_store_origin FOR EACH ROW SET @fixture_delay=SLEEP(6)'
    day_stage expired
    sale_mysql_root bk_listing -e 'DROP TRIGGER fixture_day_store_latency'
    no_extra 3
    [[ "$(ledger)" == "$expected" ]]

    restart_day_auth_chain() {
        # 重启消费端，避免把旧 Dubbo 连接超时误认成专用 ACL 拒绝。
        for service in auth listing gateway; do
            launch_packaged_app "$service"
            wait_frontend_mq_app_rpc "$service"
        done
    }
    stop_packaged_apps gateway listing auth
    cp "$w/auth.yml" "$w/auth-enabled-backup.yml"
    sed -i 's/operations: \[CHECK_LISTING_REGISTRATION_DAY_STORE\]/operations: [CHECK_LISTING_REGISTRATION_STORE]/' "$w/auth.yml"
    restart_day_auth_chain
    day_stage no-trust
    stop_packaged_apps gateway listing auth
    cp "$w/auth-enabled-backup.yml" "$w/auth.yml"
    sed -i 's/listing-registration-day-store-enabled: true/listing-registration-day-store-enabled: false/' "$w/auth.yml"
    restart_day_auth_chain
    day_stage closed
    day_stage closed-replay
    no_extra 3

    stop_packaged_apps
    mv "$w/auth-enabled-backup.yml" "$w/auth.yml"
    restart_sale_mysql
    [[ "$(ledger)" == "$expected" ]]
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    day_stage cold
    day_stage overlap
    day_stage ambiguous
    no_extra 3
    [[ "$(ledger)" == "$expected" ]]
    echo LISTING_REGISTRATION_DAY_STORE_TRUE_DUBBO_2320_COLD_OK | tee -a "$logs/result.log"
}
