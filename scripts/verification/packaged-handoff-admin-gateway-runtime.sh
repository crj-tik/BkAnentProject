#!/usr/bin/env bash
# 真实单栈合成业务；不预插案、名单、归档或问询，不改既有 QA 或外部环境。
verify_handoff_admin_gateway() {
    local before after
    sale_mysql_root bk_auth <<'SQL'
DELETE FROM auth_org_membership WHERE user_id IN (103,105);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES
    (881,'HFA_ORIGIN','合成原店','STORE',50,1881),(882,'HFA_TARGET','合成新店','STORE',50,1882);
INSERT INTO auth_role(id,role_code,role_name) VALUES(24,'ISOLATED_HANDOFF_ADMIN','隔离专项交接登记');
INSERT INTO auth_permission(permission_code,domain,operation) VALUES
 ('marketing.handoff.assignment.record','marketing','handoff.assignment.record'),
 ('marketing.handoff.duty.verify','marketing','handoff.duty.verify');
INSERT INTO auth_role_permission(role_id,permission_code) VALUES
 (24,'marketing.handoff.assignment.record'),(24,'marketing.handoff.duty.verify');
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 109,'pilot-handoff-admin',password_hash,'隔离专项管理员','ISOLATED_HANDOFF_ADMIN',tenant_code,0 FROM user_account WHERE id=102;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES(109,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES(109,24);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(109,81,1);
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
 SELECT 13,permission_code FROM auth_permission WHERE permission_code IN ('customer.create','customer.inquiry.write.own','customer.inquiry.read.own');
SQL
    isolated_handoff_stage() {
        python3 "$p/packaged-handoff-admin-gateway-probe.py" "$gwport" "$1" "$w/pass" "$marketingport" | tee -a "$logs/result.log"
    }
    isolated_handoff_snapshot() {
        sale_mysql_root <<'SQL'
START TRANSACTION READ ONLY;
SELECT * FROM bk_marketing.marketing_handoff_move_case ORDER BY auth_event_id;
SELECT * FROM bk_marketing.marketing_handoff_participant_cut ORDER BY assignment_ref,department_id,archive_version;
SELECT * FROM bk_marketing.marketing_handoff_joint_cut ORDER BY assignment_ref,department_id,cut_version;
SELECT * FROM bk_marketing.marketing_handoff_evidence ORDER BY evidence_kind,evidence_ref,evidence_version;
SELECT id,owner_user_id,broker_id,customer_id,status,checked_listing_version FROM bk_customer.customer_listing_inquiry ORDER BY id;
SELECT profile_id,company_id,store_org_id,initial_owner_user_id,initial_broker_id FROM bk_customer.customer_profile_original_store ORDER BY profile_id;
SELECT COUNT(*) FROM bk_marketing.marketing_handoff_work_receipt;
SELECT COUNT(*) FROM bk_marketing.marketing_handoff_customer_supplement_receipt;
COMMIT;
SQL
    }
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_move_case')" == 0 ]]
    isolated_handoff_stage disabled
    isolated_handoff_stage prepare
    stop_packaged_apps marketing
    sed -i 's/administrator-enabled: false/administrator-enabled: true/; /^    participants:/,+1 s/enabled: false/enabled: true/' "$w/marketing.yml"
    launch_packaged_app marketing
    wait_frontend_mq_app_rpc marketing
    isolated_handoff_stage register
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_move_case')" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_participant_cut')" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_joint_cut')" == 1 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_evidence')" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_listing_inquiry WHERE owner_user_id=103 AND broker_id=401 AND status="OPEN"')" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_listing_inquiry WHERE owner_user_id=105')" == 0 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile_original_store WHERE initial_owner_user_id=103 AND store_org_id=881')" == 1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_work_store_membership_event WHERE user_id=103 AND action_code IN ('MOVE_IN','MOVE_OUT')")" == 2 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_work_receipt')" == 0 ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_customer_supplement_receipt')" == 0 ]]
    before="$(isolated_handoff_snapshot)"
    isolated_handoff_stage warm
    [[ "$(isolated_handoff_snapshot)" == "$before" ]]
    stop_packaged_apps
    restart_sale_mysql >> "$logs/result.log"
    app_stage=-handoff-admin-cold
    for service in auth customer listing marketing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    isolated_handoff_stage cold
    after="$(isolated_handoff_snapshot)"
    [[ "$after" == "$before" ]]
    echo HANDOFF_ADMIN_FIRST_VIEW_PHYSICAL_COLD_ONCE_NO_OWNERSHIP_CHANGE_OK | tee -a "$logs/result.log"
}
