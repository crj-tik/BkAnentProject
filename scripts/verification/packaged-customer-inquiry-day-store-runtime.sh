# 旧咨询不回填；只给本轮合成账号加已存在的本人咨询权限。
verify_customer_inquiry_day_store() {
    sale_mysql_root bk_auth <<'SQL'
DELETE FROM auth_org_membership WHERE user_id IN (103,105);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
    (881,'DAY_STORE_A','合成原店','STORE',50,1881),(882,'DAY_STORE_B','合成新店','STORE',50,1882),
    (883,'DAY_STORE_C','合成重叠店','STORE',50,1883);
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission
WHERE permission_code IN ('customer.inquiry.write.own','customer.inquiry.read.own');
SQL
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted) VALUES
    (70003,'CUSTOMER','隔离合成买方甲','00000000003',401,103,0),
    (70005,'OWNER','隔离新店合成业主','00000000005',403,105,0),
    (70007,'CUSTOMER','隔离合成买方乙','00000000007',403,105,0);
SQL
    local fixture="$w/inquiry-day-auth-fixture"
    mkdir "$fixture"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/lib/BOOT-INF/classes:$cp" -d "$fixture" "$p/fixtures/PackagedRegistrationDayDirectory.java"
    "${java_env[@]}" BK_SALE_AUTH_APP_PW="$auth_app_pw" "$java_bin" -cp "$fixture:$w/lib/BOOT-INF/classes:$cp" \
        com.bkanent.auth.authorization.PackagedRegistrationDayDirectory "$db" | tee -a "$logs/result.log"
    inquiry_stage() {
        python3 "$p/packaged-customer-inquiry-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"
    }
    inquiry_snapshot() {
        sale_mysql_root bk_customer -e "
SELECT CONCAT_WS(':',o.command_id,o.inquiry_id,o.business_date,o.actor_user_id,o.broker_id,o.company_id,
  o.attributed_store_org_id,o.attributed_store_business_id,o.current_store_org_id,o.current_store_business_id,
  o.listing_id,o.listing_version,o.command_digest,o.operation_digest,o.ingress_body_hash,o.receipt_digest)
FROM customer_inquiry_day_store_origin o JOIN customer_listing_inquiry i ON i.id=o.inquiry_id AND i.listing_id=o.listing_id
  AND i.owner_user_id=o.actor_user_id AND i.broker_id=o.broker_id AND i.checked_listing_version=o.listing_version
  AND i.status='OPEN' AND i.validation_state='CONFIRMED'
JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id AND r.actor_user_id=i.owner_user_id
  AND r.operation='customer.inquiry.create' AND BINARY r.request_id=BINARY o.command_id
  AND r.status='COMPLETED' AND LOWER(HEX(r.request_hash))=o.command_digest
ORDER BY o.command_id"
    }
    inquiry_stage open
    sleep 2
    inquiry_stage prepare
    inquiry_stage legacy
    [[ -z "$(inquiry_snapshot)" ]]
    inquiry_stage move
    sleep 2
    stop_packaged_apps customer
    sed -i '/^  inquiry-day-store:/{n;s/enabled: false/enabled: true/;}' "$w/customer.yml"
    launch_packaged_app customer
    wait_frontend_mq_app_rpc customer
    inquiry_stage after
    inquiry_stage next
    inquiry_stage replay
    inquiry_stage mismatch
    local day; day="$(TZ=Asia/Shanghai date +%F)"
    local expected; expected="$(inquiry_snapshot)"
    [[ "$(printf '%s\n' "$expected" | wc -l)" == 2 ]]
    [[ "$expected" =~ inquiry-day-after:[0-9]+:$day:103:401:50:881:1881:882:1882: ]]
    [[ "$expected" =~ inquiry-day-next:[0-9]+:$day:105:403:50:882:1882:882:1882: ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_listing_inquiry')" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_day_store_origin')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_command_receipt')" == 3 ]]
    stop_packaged_apps
    restart_sale_mysql
    [[ "$(inquiry_snapshot)" == "$expected" ]]
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    inquiry_stage cold
    [[ "$(inquiry_snapshot)" == "$expected" ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_listing_inquiry')" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_day_store_origin')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_command_receipt')" == 3 ]]
    echo CUSTOMER_INQUIRY_DAY_STORE_TRUE_FOUR_SERVICES_2410_COLD_OK | tee -a "$logs/result.log"
}
