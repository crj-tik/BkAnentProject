# 不用旧咨询的门店来源：本用例未打开 Customer 日票，仍通过真实咨询来源检查。
verify_formal_appointment_day_store() {
    sale_mysql_root bk_auth <<'SQL'
DELETE FROM auth_org_membership WHERE user_id IN (103,105);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
    (881,'DAY_STORE_A','合成原店','STORE',50,1881),(882,'DAY_STORE_B','合成新店','STORE',50,1882);
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission WHERE permission_code IN
 ('customer.inquiry.write.own','customer.inquiry.read.own','listing.viewing.appointment.write.own','listing.viewing.appointment.read.own','customer.viewing.appointment.source.own');
SQL
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted) VALUES
    (70003,'CUSTOMER','隔离合成预约甲','00000000003',401,103,0),
    (70005,'OWNER','隔离合成预约业主','00000000005',403,105,0),
    (70007,'CUSTOMER','隔离合成预约乙','00000000007',403,105,0);
SQL
    local fixture="$w/appointment-day-auth-fixture"
    mkdir "$fixture"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/lib/BOOT-INF/classes:$cp" -d "$fixture" "$p/fixtures/PackagedRegistrationDayDirectory.java"
    "${java_env[@]}" BK_SALE_AUTH_APP_PW="$auth_app_pw" "$java_bin" -cp "$fixture:$w/lib/BOOT-INF/classes:$cp" \
        com.bkanent.auth.authorization.PackagedRegistrationDayDirectory "$db" | tee -a "$logs/result.log"
    prepare_stage() {
        python3 "$p/packaged-customer-inquiry-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"
    }
    appointment_stage() {
        python3 "$p/packaged-formal-appointment-day-store-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"
    }
    appointment_snapshot() {
        sale_mysql_root bk_listing -e "
SELECT CONCAT_WS(':',o.command_id,o.appointment_id,o.business_date,o.actor_user_id,o.broker_id,o.company_id,
  o.attributed_store_org_id,o.attributed_store_business_id,o.current_store_org_id,o.current_store_business_id,
  o.listing_id,o.listing_version,o.inquiry_id,o.planned_ms,o.command_digest,o.customer_evidence_digest,
  o.operation_digest,o.ingress_body_hash,o.receipt_digest)
FROM listing_viewing_appointment_day_store_origin o JOIN listing_viewing_appointment a ON a.appointment_id=o.appointment_id
  AND a.listing_id=o.listing_id AND a.listing_version=o.listing_version AND a.inquiry_id=o.inquiry_id AND a.planned_ms=o.planned_ms
  AND a.actor_user_id=o.actor_user_id AND a.broker_id=o.broker_id AND a.status='SCHEDULED' AND a.request_id=o.command_id
  AND LOWER(HEX(a.request_hash))=o.command_digest
ORDER BY o.command_id"
    }
    appointment_counts() {
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 3 ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment_day_store_origin')" == 2 ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_temporary_viewing_appointment')" == 0 ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment_cancellation')" == 0 ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_day_store_origin')" == 0 ]]
    }
    prepare_stage open
    sleep 2
    prepare_stage prepare
    appointment_stage prepare
    if [[ "${BK_FORMAL_APPOINTMENT_ELIGIBILITY_PROBE:-0}" == 1 ]]; then
        appointment_stage qualify
        appointment_stage advance-and-qualify
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 0 ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment_cancellation')" == 0 ]]
    fi
    appointment_stage legacy
    [[ -z "$(appointment_snapshot)" ]]
    prepare_stage move
    sleep 2
    stop_packaged_apps listing
    sed -i '/^  viewing-appointment-day-store:/{n;s/enabled: false/enabled: true/;}' "$w/listing.yml"
    launch_packaged_app listing
    wait_frontend_mq_app_rpc listing
    appointment_stage after
    appointment_stage next
    appointment_stage replay
    appointment_stage mismatch
    local day; day="$(TZ=Asia/Shanghai date +%F)"
    local expected; expected="$(appointment_snapshot)"
    [[ "$(printf '%s\n' "$expected" | wc -l)" == 2 ]]
    [[ "$expected" =~ formal-appointment-after:[0-9a-f-]+:$day:103:401:50:881:1881:882:1882: ]]
    [[ "$expected" =~ formal-appointment-next:[0-9a-f-]+:$day:105:403:50:882:1882:882:1882: ]]
    appointment_counts
    stop_packaged_apps
    restart_sale_mysql
    [[ "$(appointment_snapshot)" == "$expected" ]]
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    appointment_stage cold
    [[ "$(appointment_snapshot)" == "$expected" ]]
    appointment_counts
    echo 'FORMAL_APPOINTMENT_DAY_STORE_TRUE_FOUR_SERVICES_2420_COLD_OK' | tee -a "$logs/result.log"
}
