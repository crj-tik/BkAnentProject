# Customer 比对发生在 Listing 写事务之前，本例不证明跨库写入原子性。
verify_relist_owner_revision() {
    relist_stage() {
        BK_RELIST_MYSQL="$mysql_base/bin/mysql" BK_RELIST_MYSQL_PORT="$mysql_port" BK_RELIST_MYSQL_PW="$mysql_root_pw" \
            python3 "$p/packaged-relist-owner-revision-probe.py" "$gwport" "$listingport" "$w/pass" "$1" | tee -a "$logs/result.log"
    }
    relist_snapshot() {
        sale_mysql_root bk_listing -e "SELECT CONCAT_WS(':',l.status,l.version,a.application_id,a.type,a.submitted_version,
            a.owner_identity_revision,a.status,a.snapshot_version,r.review_id,r.decision,r.status_record_id)
        FROM listing_info l JOIN listing_application a ON a.listing_id=l.id
        JOIN listing_application_review r ON r.application_id=a.application_id ORDER BY a.owner_identity_revision,r.decision"
    }
    relist_check() {
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_delist_snapshot')" == 0 ]]
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_application_review WHERE decision='APPROVE'")" == 2 ]]
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_application_review WHERE decision='RETURN'")" == 1 ]]
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_application_review WHERE request_id='test-relist-stale-owner'")" == 0 ]]
        [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_status_record WHERE action='LISTING_APPROVED'")" == 2 ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT identity_revision FROM customer_profile WHERE id=70001')" == 1 ]]
    }
    relist_stage warm
    relist_check
    local expected; expected="$(relist_snapshot)"
    [[ "$(printf '%s\n' "$expected" | wc -l)" == 3 ]]
    stop_packaged_apps
    restart_sale_mysql
    [[ "$(relist_snapshot)" == "$expected" ]]
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    relist_stage cold
    relist_check
    [[ "$(relist_snapshot)" == "$expected" ]]
}

