verify_inquiry_status_origin() {
    sale_mysql_root bk_auth <<'SQL'
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission
WHERE permission_code IN ('customer.inquiry.write.own','customer.inquiry.read.own');
SQL
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted) VALUES
    (70003,'CUSTOMER','合成咨询状态买方','00000000003',401,103,0);
SQL
    inquiry_status_stage() {
        python3 "$p/packaged-inquiry-status-origin-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"
    }
    inquiry_status_snapshot() {
        sale_mysql_root bk_customer -e "
SELECT CONCAT_WS(':',o.inquiry_id,o.status_before,o.status_after,o.action_code,o.company_id,o.actor_user_id,
  o.responsible_broker_id,o.listing_id,o.checked_listing_version,o.ingress_body_sha256,o.signed_scope_sha256)
FROM customer_inquiry_status_origin o
JOIN customer_listing_inquiry i ON i.id=o.inquiry_id AND i.owner_user_id=o.actor_user_id AND i.broker_id=o.responsible_broker_id
  AND i.listing_id=o.listing_id AND BINARY i.checked_listing_version=BINARY o.checked_listing_version AND i.checked_at=o.checked_at
ORDER BY o.inquiry_id,o.occurred_ms"
    }
    inquiry_status_stage prepare
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_status_origin')" == 0 ]]
    inquiry_status_stage warm
    # 模拟咨询已被重新核验至另一房源版后的确定性输入；状态入口不得沿用创建时旧版。
    sale_mysql_root bk_customer -e "UPDATE customer_listing_inquiry i JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id
        SET i.checked_listing_version='2',i.checked_at=DATE_ADD(i.checked_at,INTERVAL 1 SECOND)
        WHERE r.request_id='inquiry-status-origin-drift'"
    inquiry_status_stage drift
    local expected; expected="$(inquiry_status_snapshot)"
    [[ "$expected" == *":OPEN:FOLLOWING:OWNER_STATUS_UPDATE:50:103:401:"* ]]
    [[ "$expected" == *":FOLLOWING:CLOSED:OWNER_STATUS_UPDATE:50:103:401:"* ]]
    [[ "$(printf '%s\n' "$expected" | wc -l)" == 3 ]]
    [[ "$expected" =~ :OPEN:FOLLOWING:OWNER_STATUS_UPDATE:50:103:401:[0-9]+:2:[0-9a-f]{64}: ]]
    local body_digest; body_digest="$(printf '%s' '{"status": "FOLLOWING"}' | sha256sum | cut -d' ' -f1)"
    [[ "$expected" == *":$body_digest:"* ]]
    # 隔离故障注入，来源行不能写时原状态必须回滚。
    sale_mysql_root bk_customer -e "CREATE TRIGGER fixture_inquiry_status_origin_fail BEFORE INSERT ON customer_inquiry_status_origin FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated status origin rollback'"
    inquiry_status_stage rollback
    sale_mysql_root bk_customer -e 'DROP TRIGGER fixture_inquiry_status_origin_fail'
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_listing_inquiry WHERE status='OPEN'")" == 1 ]]
    [[ "$(inquiry_status_snapshot)" == "$expected" ]]
    stop_packaged_apps
    restart_sale_mysql
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    inquiry_status_stage cold
    [[ "$(inquiry_status_snapshot)" == "$expected" ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_status_origin')" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_trip')" == 0 ]]
    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 0 ]]
    echo 'CUSTOMER_INQUIRY_STATUS_2610_EXACT_OWNER_ATOMIC_ROLLBACK_NATIVE_COLD_OK' | tee -a "$logs/result.log"
}
