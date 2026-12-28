# 仅本次显式回环验收；不修改受管租户、默认权限或迁移。
prepare_exact_viewing_anomaly() {
    # 3650/3660 已由完整受管初始化建立正式历史账与审核权限；隔离演习只额外建原异常来源表。
    # 不重复执行旧隔离历史索引/权限定义，避免同名索引或目录键冲突。
    sed -n '/^CREATE TABLE IF NOT EXISTS rehearsal_temporary_viewing_anomaly_origin (/,/^);/p' \
        "$p/fixtures/customer-viewing-history-isolated.sql" | sale_mysql_root bk_customer
    sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id)
VALUES(881,'A5_STORE_A','合成原店','STORE',50,1881),(882,'A5_STORE_B','合成另一店','STORE',50,1882);
INSERT INTO auth_permission(permission_code,domain,operation) VALUES
 ('customer.viewing.anomaly.read.exact','customer','viewing.anomaly.read.exact');
INSERT INTO auth_role(id,role_code,role_name) VALUES
 (181,'A5_HISTORY_REVIEW','合成历史补录审阅'),(182,'A5_ANOMALY_READ','合成同店指定经理');
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
SELECT 109,'pilot-history-manager',password_hash,'合成补录经理','A5_HISTORY_REVIEW',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
SELECT 110,'pilot-exact-manager',password_hash,'合成异常经理','A5_ANOMALY_READ',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES(109,'ACTIVE'),(110,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES(109,181),(110,182);
INSERT INTO auth_role_permission(role_id,permission_code) VALUES (181,'customer.viewing.history.review'),(182,'customer.viewing.anomaly.read.exact');
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission WHERE permission_code IN
 ('customer.viewing.write.own','customer.viewing.read.own','customer.temporary-buyer.read.own','customer.temporary-buyer.verify.own');
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 11,permission_code FROM auth_permission WHERE permission_code='auth.business-identity.manage';
SQL
}
verify_exact_viewing_anomaly() {
    local name before after
    if [[ "${BK_VIEWING_EXACT_ANOMALY_ONLY:-0}" != 1 ]]; then
        app_stage=-anomaly-warm
        for name in "${app_names[@]}"; do launch_packaged_app "$name"; wait_frontend_mq_app_rpc "$name"; done
    fi
    viewing_exact_stage() {
        BK_RELIST_MYSQL="$mysql_base/bin/mysql" BK_RELIST_MYSQL_PORT="$mysql_port" BK_RELIST_MYSQL_PW="$mysql_root_pw" \
          python3 "$p/packaged-viewing-anomaly-native.py" "$gwport" "$w/pass" "$w/exact-anomaly.json" "$1" | tee -a "$logs/result.log"
    }
    viewing_exact_snapshot() {
        sale_mysql_root bk_customer -e "SELECT CONCAT_WS(':',p.trip_id,p.listing_id,p.company_id,p.actor_user_id,p.broker_id,p.occurred_claim_ms,HEX(p.request_digest),p.signed_scope_sha256)
        FROM customer_formal_viewing_registration_origin p JOIN customer_actual_viewing_trip t ON p.trip_id=t.trip_id AND p.request_digest=t.request_hash
        JOIN customer_actual_viewing_item i ON p.trip_id=i.trip_id AND p.listing_id=i.listing_id AND i.time_basis='AFTER_SIGNING_APPROVAL_DAY_ANOMALY'
        WHERE t.request_id='native-exact-formal-anomaly';
        SELECT CONCAT_WS(':',p.trip_id,p.listing_id,p.company_id,p.actor_user_id,p.broker_id,p.occurred_ms,HEX(p.request_digest),p.signed_scope_sha256)
        FROM rehearsal_temporary_viewing_anomaly_origin p JOIN customer_temporary_actual_viewing_trip t ON CAST(p.trip_id AS BINARY)=CAST(t.trip_id AS BINARY) AND p.request_digest=t.request_hash
        JOIN customer_temporary_actual_viewing_item i ON CAST(p.trip_id AS BINARY)=CAST(i.trip_id AS BINARY) AND p.listing_id=i.listing_id AND i.business_count_eligible=0
        WHERE t.request_id='native-exact-temporary-anomaly';"
    }
    viewing_exact_stage warm
    before="$(viewing_exact_snapshot)"
    [[ "$(printf '%s\n' "$before" | grep -Ec '^[0-9a-f-]+:[0-9]+:50:103:401:[0-9]+:[0-9A-F]{64}:[0-9a-f]{64}$')" == 2 ]]
    stop_packaged_apps
    restart_sale_mysql >> "$logs/result.log"
    app_stage=-anomaly-cold
    for name in "${app_names[@]}"; do launch_packaged_app "$name"; wait_frontend_mq_app_rpc "$name"; done
    viewing_exact_stage cold
    after="$(viewing_exact_snapshot)"
    [[ "$after" == "$before" ]]
    stop_packaged_apps
    echo 'VIEWING_ANOMALY_NATIVE_SIGNED_EXACT_FORMAL_TEMPORARY_STORE_SCOPE_COLD_OK' | tee -a "$logs/result.log"
}
