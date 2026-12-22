#!/usr/bin/env bash
# 仅本次回环合成库。真实 HR 人员流程不接入，状态夹具不代表产品操作。
verify_packaged_hr_handoff() {
    local immutable registered fixture="$w/hr-rebuild-fixture"
    # 旧单独 HR 入站探针也只消费受管表，不能重新创建已经存在的收件账。
    [[ "$(sale_mysql_root bk_marketing < "$root/docker/mysql/checks/marketing-hr-case-storage.sql")" == 1 ]]
    mkdir -m 700 "$fixture"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$cp" -d "$fixture" "$p/fixtures/PackagedHrIngressRebuildProbe.java"
    hr_phase() {
        "${java_env[@]}" "$java_bin" -XX:ActiveProcessorCount=2 -Xmx192m -cp "$fixture:$cp" \
            PackagedHrIngressRebuildProbe "$gwport" "$marketingport" "$1" "$w/hr-fixture.pem" "$w/hr-untrusted.pem" "$w/hr-rebuild-case-refs" | tee -a "$logs/result.log"
    }
    hr_business_snapshot() {
        sale_mysql_root <<'SQL'
START TRANSACTION READ ONLY;
SELECT user_id,status,permission_revision,credential_epoch FROM bk_auth.auth_user_authorization_state WHERE user_id IN (103,104,105) ORDER BY user_id;
SELECT user_id,org_id,status,is_primary FROM bk_auth.auth_org_membership WHERE user_id IN (103,104,105) ORDER BY user_id,org_id;
SELECT id,owner_user_id,broker_id,deleted FROM bk_customer.customer_profile ORDER BY id;
SELECT COUNT(*) FROM bk_marketing.marketing_handoff_move_case;
SELECT COUNT(*) FROM bk_marketing.marketing_handoff_joint_cut;
SELECT COUNT(*) FROM bk_marketing.marketing_handoff_participant_cut;
COMMIT;
SQL
    }
    hr_phase disabled
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_hr_handoff_request')" == 0 ]]
    # 仅一次性合成身份，特意让离职样例在请求到达前已停用。本系统不会更改或恢复它。
    sale_mysql_root bk_auth -e "UPDATE auth_org_membership SET org_id=81 WHERE user_id=104 AND org_id=83; UPDATE auth_user_authorization_state SET status='DISABLED' WHERE user_id=104 AND status='ACTIVE'"
    [[ "$(sale_mysql_root bk_auth -e 'SELECT status FROM auth_user_authorization_state WHERE user_id=104')" == DISABLED ]]
    immutable="$(hr_business_snapshot)"
    stop_packaged_apps gateway marketing
    sed -i '/^  hr-rehearsal:/,+1 s/enabled: false/enabled: true/' "$w/gw.yml" "$w/marketing.yml"
    launch_packaged_app marketing
    launch_packaged_app gateway
    hr_phase warm
    [[ "$(sale_mysql_root bk_marketing -e "SELECT COUNT(*) FROM marketing_hr_handoff_request WHERE caller='hr-system' AND company_id=50 AND case_state='PENDING_SOURCE_VERIFICATION' AND proposed_receiver_user_id=105 AND ((kind='TRANSFER' AND outgoing_user_id=103) OR (kind='RESIGNATION' AND outgoing_user_id=104))")" == 2 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_hr_handoff_nonce')" == 4 ]]
    [[ "$(hr_business_snapshot)" == "$immutable" ]]
    registered="$(sale_mysql_root bk_marketing -e 'SELECT * FROM marketing_hr_handoff_request ORDER BY external_request_id')"
    stop_packaged_apps
    restart_sale_mysql >> "$logs/result.log"
    app_stage=-hr-handoff-cold
    for service in auth customer listing marketing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    hr_phase cold
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT * FROM marketing_hr_handoff_request ORDER BY external_request_id')" == "$registered" ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_hr_handoff_nonce')" == 6 ]]
    [[ "$(hr_business_snapshot)" == "$immutable" ]]
    echo HR_REBUILD_NATIVE_MYSQL_TRUE_COLD_SAME_CASES_AND_NO_PERSON_OR_BUSINESS_WRITES_OK | tee -a "$logs/result.log"
}
