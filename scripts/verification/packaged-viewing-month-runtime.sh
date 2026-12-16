# 不开启发布、站外通知或月结审批；只验证既有真实事实在两端月界与冷启动的保留。
verify_viewing_month() {
    sale_mysql_root bk_auth <<'SQL'
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission WHERE permission_code IN
 ('customer.viewing.read.own','customer.viewing.write.own','customer.viewing.feedback.confirm.own','customer.temporary-buyer.verify.own','customer.temporary-buyer.read.own');
SQL
    viewing_stage() {
        BK_RELIST_MYSQL="$mysql_base/bin/mysql" BK_RELIST_MYSQL_PORT="$mysql_port" BK_RELIST_MYSQL_PW="$mysql_root_pw" \
          python3 "$p/packaged-viewing-month-probe.py" "$gwport" "$listingport" "$w/pass" "$1" | tee -a "$logs/result.log"
    }
    viewing_snapshot() {
        sale_mysql_root bk_customer -e "SELECT CONCAT_WS(':',t.trip_id,t.request_id,t.recorded_ms,t.owner_user_id,i.listing_id,
          i.occurred_ms,i.time_basis,i.anomaly_reason,f.revision_id,f.feedback_version,f.confirmed_ms)
          FROM customer_actual_viewing_trip t JOIN customer_actual_viewing_item i ON i.trip_id=t.trip_id
          JOIN customer_actual_viewing_feedback f ON f.trip_id=i.trip_id AND f.listing_id=i.listing_id ORDER BY t.request_id"
    }
    if [[ "${BK_VIEWING_PROFILE_ORIGIN_PROBE:-0}" == 1 ]]; then
        verify_viewing_profile_origin
        return
    fi
    if [[ "$viewing_month_guard_probe" == 1 ]]; then
        verify_viewing_month_guard
        return
    fi
    viewing_stage warm
    local expected; expected="$(viewing_snapshot)"
    [[ "$(printf '%s\n' "$expected" | wc -l)" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_trip')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_item')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_feedback')" == 2 ]]
    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 0 ]]
    stop_packaged_apps
    restart_sale_mysql
    [[ "$(viewing_snapshot)" == "$expected" ]]
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    viewing_stage cold
    if [[ "${BK_OWN_VIEWING_MONTH_PROBE:-0}" == 1 ]]; then
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_temporary_actual_viewing_trip')" == 2 ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_temporary_actual_viewing_item WHERE business_count_eligible IS NULL')" == 1 ]]
    fi
    [[ "$(viewing_snapshot)" == "$expected" ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_trip')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_item')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_feedback')" == 2 ]]
}


verify_viewing_month_guard() {
    local candidate="$root/customer-service/target/customer-service-1.0.0-SNAPSHOT.jar"
    local baseline; baseline="$(realpath "$BK_VIEWING_MONTH_BASELINE_CUSTOMER_JAR")"
    [[ "$candidate" != "$baseline" && "$(sha256sum "$candidate" | cut -d' ' -f1)" != "$(sha256sum "$baseline" | cut -d' ' -f1)" ]]
    local args_i slot=-1
    for args_i in "${!packaged_customer_argv[@]}"; do
        if [[ "${packaged_customer_argv[$args_i]}" == "$candidate" ]]; then slot="$args_i"; break; fi
    done
    [[ "$slot" != -1 ]]
    stop_packaged_apps customer
    packaged_customer_argv[$slot]="$baseline"
    launch_packaged_app customer
    wait_frontend_mq_app_rpc customer
    viewing_stage warm
    local old; old="$(viewing_snapshot)"
    [[ -n "$old" ]]
    stop_packaged_apps
    packaged_customer_argv[$slot]="$candidate"
    restart_sale_mysql
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    viewing_stage cold
    local origin=""
    if [[ "${BK_VIEWING_INQUIRY_ORIGIN_PROBE:-0}" == 1 ]]; then
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_formal_viewing_registration_origin')" == 0 ]]
    fi
    viewing_stage guard
    local current; current="$(viewing_snapshot)"
    if [[ "${BK_VIEWING_INQUIRY_ORIGIN_PROBE:-0}" == 1 ]]; then
        origin="$(read_viewing_registration_origin)"
        [[ "$origin" =~ ^[0-9a-f-]+:90002:1:50:103:401:[0-9a-f]{64}:[0-9a-f]{64}$ ]]
        local body_digest
        body_digest="$(python3 - "$w/viewing-month-guard.json" <<'PYHASH'
import hashlib,json,sys
with open(sys.argv[1]) as stream:
    body = json.load(stream)["current"][0][2]
    print(hashlib.sha256(json.dumps(body).encode()).hexdigest())
PYHASH
)"
        [[ "$origin" == *":$body_digest:"* ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_formal_viewing_registration_origin')" == 1 ]]
        # 隔离库刻意让来源行写失败：原行程和逐套事实必须同事务回滚。
        sale_mysql_root bk_customer -e "CREATE TRIGGER fixture_viewing_origin_failure BEFORE INSERT ON customer_formal_viewing_registration_origin FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture origin write must roll back'"
        viewing_stage registration-origin-rollback
        sale_mysql_root bk_customer -e "DROP TRIGGER fixture_viewing_origin_failure"
        [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_actual_viewing_trip WHERE request_id='viewing-origin-atomic-write-failure'")" == 0 ]]
        [[ "$(read_viewing_registration_origin)" == "$origin" ]]
        echo 'FORMAL_VIEWING_SIGNED_REGISTRATION_ORIGIN_EXACT_SINGLE_ATOMIC_ROLLBACK_OK'
    fi
    [[ "$current" == "$old" ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_trip')" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_temporary_actual_viewing_trip')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_item')" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_temporary_actual_viewing_item')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_feedback')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_temporary_actual_viewing_feedback')" == 0 ]]
    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 0 ]]
    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_temporary_viewing_appointment')" == 0 ]]
    stop_packaged_apps
    restart_sale_mysql
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    viewing_stage guard-cold
    if [[ "${BK_VIEWING_INQUIRY_ORIGIN_PROBE:-0}" == 1 ]]; then
        [[ "$(read_viewing_registration_origin)" == "$origin" ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_formal_viewing_registration_origin')" == 1 ]]
        echo 'FORMAL_VIEWING_SIGNED_REGISTRATION_ORIGIN_COLD_EXACT_NO_LEGACY_BACKFILL_OK'
    fi
    [[ "$(viewing_snapshot)" == "$old" ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT (SELECT COUNT(*) FROM customer_actual_viewing_trip)+(SELECT COUNT(*) FROM customer_temporary_actual_viewing_trip)')" == 5 ]]
}

read_viewing_registration_origin() {
    sale_mysql_root bk_customer -e "
SELECT CONCAT_WS(':',o.trip_id,o.inquiry_id,o.inquiry_listing_version,o.company_id,o.actor_user_id,o.broker_id,
 o.ingress_body_sha256,o.signed_scope_sha256)
FROM customer_formal_viewing_registration_origin o
JOIN customer_actual_viewing_trip t ON t.trip_id=o.trip_id AND t.owner_user_id=o.actor_user_id
  AND t.broker_id=o.broker_id AND t.recorded_ms=o.recorded_ms AND t.request_hash=o.request_digest
JOIN customer_actual_viewing_item i ON i.trip_id=o.trip_id AND i.listing_id=o.listing_id
  AND i.source_inquiry_id=o.inquiry_id AND BINARY i.checked_listing_version=BINARY o.inquiry_listing_version AND i.occurred_ms=o.occurred_claim_ms
JOIN customer_listing_inquiry q ON q.id=o.inquiry_id AND q.checked_at=o.inquiry_checked_at
  AND q.customer_id=t.buyer_id AND q.owner_user_id=o.actor_user_id AND q.broker_id=o.broker_id
WHERE t.request_id='month-guard-formal-valid'"
}

verify_viewing_profile_origin() {
    sale_mysql_root bk_auth <<'SQL'
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission
WHERE permission_code IN ('customer.create','customer.update.own','customer.inquiry.write.own');
SQL
    local expected actual
    viewing_profile_origin_snapshot() {
        sale_mysql_root bk_customer -e "
SELECT CONCAT_WS(':',t.request_id,t.buyer_id,o.profile_identity_revision_at_registration,
 IF(c.profile_id IS NULL,'UNKNOWN','MATCH'),o.signed_scope_sha256)
FROM customer_formal_viewing_registration_origin o JOIN customer_actual_viewing_trip t ON t.trip_id=o.trip_id
 AND t.buyer_id=o.profile_id_at_registration AND t.recorded_ms=o.recorded_ms AND t.request_hash=o.request_digest
LEFT JOIN customer_profile_creation_origin c ON c.profile_id=o.profile_id_at_registration
 AND c.initial_identity_revision=o.profile_identity_revision_at_registration AND c.company_id=o.company_id
 AND c.actor_user_id=o.actor_user_id AND c.responsible_broker_id=o.broker_id
ORDER BY t.request_id"
    }
    viewing_stage profile-origin-warm
    expected="$(viewing_profile_origin_snapshot)"
    [[ "$(printf '%s\\n' "$expected" | grep -Ec '^profile-origin-(revision-[01]|legacy):')" == 3 ]]
    [[ "$expected" =~ profile-origin-revision-0:[0-9]+:0:MATCH:[0-9a-f]{64} ]]
    [[ "$expected" =~ profile-origin-revision-1:[0-9]+:1:UNKNOWN:[0-9a-f]{64} ]]
    [[ "$expected" =~ profile-origin-legacy:79999:0:UNKNOWN:[0-9a-f]{64} ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile_creation_origin')" == 2 ]]
    # 证明错档相同修订确实存在，但原比对绝不按经纪/修订脱离档案 ID。
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile_creation_origin WHERE initial_identity_revision=0 AND actor_user_id=103')" == 2 ]]
    sale_mysql_root bk_customer -e "CREATE TRIGGER fixture_viewing_profile_origin_fail BEFORE INSERT ON customer_formal_viewing_registration_origin FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated viewing origin rollback'"
    viewing_stage profile-origin-fail
    sale_mysql_root bk_customer -e 'DROP TRIGGER fixture_viewing_profile_origin_fail'
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_trip')" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_item')" == 3 ]]
    [[ "$(viewing_profile_origin_snapshot)" == "$expected" ]]
    stop_packaged_apps
    restart_sale_mysql
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    viewing_stage profile-origin-cold
    [[ "$(viewing_profile_origin_snapshot)" == "$expected" ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_formal_viewing_registration_origin')" == 3 ]]
    echo VIEWING_PROFILE_ORIGIN_2670_TRUE_GATEWAY_COLD_OK | tee -a "$logs/result.log"
}
