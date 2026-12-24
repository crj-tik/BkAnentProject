# 只复用当前已通过的1.2独占同框启动，实际业务为本轮经纪手机号。
customer_mobile14_prepare(){
    [[ -f "$w/customer-match12-isolated" && "$mode" == --source-only ]]
    [[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/auth-broker-mobile.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_broker_mobile')" == 0 ]]
    [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_broker_mobile_history')" == 0 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_user_business_identity WHERE identity_type='BROKER' AND user_id IN (103,105)")" == 2 ]]
    sale_mysql_root bk_auth -e "INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id)
        VALUES (882,'MOBILE14_QA_NEXT','合成下一门店','STORE',50,1882)" >/dev/null
    printf 'DISPOSABLE_CUSTOMER_MOBILE14\n' > "$w/customer-mobile14-isolated"
    echo CUSTOMER_MOBILE14_NATIVE_FRESH304_ACTUAL_EXISTING_BROKER_UNKNOWN_NOT_BACKFILLED_OK
}
customer_mobile14_verify(){
    [[ -f "$w/customer-mobile14-isolated" && "${#app_names[@]}" == 4 ]]
    python3 "$p/packaged-customer-mobile14-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_broker_mobile")" == 2 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_broker_mobile_history")" == 5 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_broker_mobile_history h JOIN auth_authorization_outbox o ON o.event_id=h.event_id
        JOIN auth_authorization_audit a ON a.event_id=h.event_id AND a.actor_id=h.operator_user_id AND a.actor_revision=h.operator_revision
        AND a.target_type='USER' AND a.target_id=h.subject_user_id AND a.action LIKE 'BROKER_MOBILE_%'
        WHERE h.operator_user_id=101")" == 5 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_broker_mobile m JOIN auth_user_business_identity i
        ON i.user_id=m.user_id AND i.identity_type='BROKER' AND i.identity_id=401 WHERE m.user_id=103")" == 1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_broker_mobile_history WHERE subject_user_id=103")" == 2 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_org_membership WHERE user_id=103 AND org_id=882 AND status='ACTIVE' AND is_primary=1")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile WHERE owner_user_id=103 AND profile_type IN ('CUSTOMER','OWNER') AND mobile='+12025550149'")" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(DISTINCT profile_type) FROM customer_profile WHERE owner_user_id=103 AND mobile='+12025550149'")" == 2 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(p.permission_code ORDER BY p.permission_code)
         FROM auth_role_permission p JOIN auth_role r ON r.id=p.role_id WHERE r.role_code='PLATFORM_ADMIN'")" == 'auth.roles.manage,auth.users.manage' ]]
    [[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/auth-broker-mobile.sql")" == 1 ]]
    echo CUSTOMER_MOBILE14_NATIVE_PHYSICAL_CURRENT_UNIQUE_RELEASE_HISTORY_ACTOR_NO_CUSTOMER_OWNER_UNIQUENESS_OK | tee -a "$logs/result.log"
}
