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
    viewing_stage guard
    local current; current="$(viewing_snapshot)"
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
    [[ "$(viewing_snapshot)" == "$old" ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT (SELECT COUNT(*) FROM customer_actual_viewing_trip)+(SELECT COUNT(*) FROM customer_temporary_actual_viewing_trip)')" == 5 ]]
}
