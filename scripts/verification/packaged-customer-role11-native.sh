# 仅当前隔离单角色验收；不会加载真实目标数据。
customer_role11_upgrade(){
    [[ "$mode" == --source-only && "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='bk_customer' AND TABLE_NAME='customer_profile_role'")" == 0 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile')" == 0 ]]
    # 三个已删除的合成旧行只为验证实际3090迁移，不作为活跃业务或原已签受权事实。
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted)
 VALUES (70021,'CUSTOMER','合成旧买方','00000007021',70021,71021,1),
        (70022,'OWNER','合成旧卖方','00000007022',NULL,71022,1),
        (70023,'UNKNOWN','合成未知类型','00000007023',NULL,NULL,1);
SQL
    local main_query="SELECT id,SHA2(CAST(JSON_ARRAY(id,profile_type,name,mobile,wechat_no,gender,intention,preferred_area,preferred_layout,budget_min,budget_max,preferred_area_min,preferred_area_max,broker_id,source_channel,remark,created_at,updated_at,deleted,owner_user_id,identity_revision) AS CHAR),256) FROM customer_profile ORDER BY id"
    local role_query="SELECT profile_id,role_code,owner_user_id,broker_id,role_version,source_kind,created_by_user_id FROM customer_profile_role ORDER BY profile_id,role_code"
    sale_mysql_root bk_customer -e "$main_query" > "$w/customer-role11-old.before"
    local -a managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
        BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
        MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
    "${managed[@]}" > "$logs/customer-role11-3090-upgrade.log" 2>&1
    grep -Fx 'Verified customer-single-profile-role-20261224-v1' "$logs/customer-role11-3090-upgrade.log" >/dev/null
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-single-profile-role.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_role WHERE profile_id=70021 AND role_code='CUSTOMER' AND owner_user_id=70021 AND broker_id=71021 AND role_version=1 AND source_kind='LEGACY_OBSERVED' AND created_by_user_id IS NULL")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_role WHERE profile_id=70022 AND role_code='OWNER' AND owner_user_id IS NULL AND broker_id=71022 AND role_version=1 AND source_kind='LEGACY_OBSERVED' AND created_by_user_id IS NULL")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile_role')" == 2 ]]
    diff -q "$w/customer-role11-old.before" <(sale_mysql_root bk_customer -e "$main_query")
    sale_mysql_root bk_customer -e "$role_query" > "$w/customer-role11-role.before"
    "${managed[@]}" > "$logs/customer-role11-3090-repeat.log" 2>&1
    grep -Fx 'Verified previously applied customer-single-profile-role-20261224-v1' "$logs/customer-role11-3090-repeat.log" >/dev/null
    diff -q "$w/customer-role11-old.before" <(sale_mysql_root bk_customer -e "$main_query")
    diff -q "$w/customer-role11-role.before" <(sale_mysql_root bk_customer -e "$role_query")
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-single-profile-role.sql")" == 1 ]]
    # 仅本库旧合成同一行事务联动断言，不生成历史授权、不提交回填、不触碰既有UCID证据。
    local compat_witness
    compat_witness="$(sale_mysql_root bk_customer <<'SQL'
START TRANSACTION;
UPDATE customer_profile SET owner_user_id=70022,updated_at=updated_at WHERE id=70022 AND owner_user_id IS NULL AND broker_id=71022;
SELECT CONCAT(p.owner_user_id,':',r.owner_user_id,':',r.role_version,':',r.created_by_user_id IS NULL)
 FROM customer_profile p JOIN customer_profile_role r ON r.profile_id=p.id
 WHERE p.id=70022 AND r.role_code='OWNER' AND r.broker_id=71022;
ROLLBACK;
SQL
)"
    [[ "$compat_witness" == 70022:70022:2:1 ]]
    diff -q "$w/customer-role11-old.before" <(sale_mysql_root bk_customer -e "$main_query")
    diff -q "$w/customer-role11-role.before" <(sale_mysql_root bk_customer -e "$role_query")
    echo CUSTOMER_ROLE11_NATIVE_COMPAT_OWNER_UPDATE_ATOMIC_ROLLBACK_UNKNOWN_HISTORY_UNCHANGED_OK
    echo CUSTOMER_ROLE11_NATIVE_MANAGED_300_TO_301_REPEAT_ORIGINAL_HISTORY_EXACT_UNKNOWN_NOT_GUESSED_OK
}

customer_role11_pure_role(){
    [[ -f "$w/hr-full-isolated" && "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    # 复用已批准的现行合成管理权限，显式构造纯角色目标，绝不恢复账号标记自动扩权。
    [[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT((SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      ':',(SELECT COUNT(*) FROM auth_role WHERE role_code='PLATFORM_ADMIN' AND active=1 AND deleted=0 AND assignable=0),
      ':',(SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id WHERE r.role_code='PLATFORM_ADMIN'),
      ':',(SELECT COUNT(*) FROM user_account u JOIN auth_user_authorization_state s ON s.user_id=u.id
          WHERE u.id=101 AND u.username='pilot-admin' AND u.tenant_code='rehearsal' AND u.deleted=0
            AND u.account_status='ACTIVE' AND s.status='ACTIVE'))")" == 0:1:0:1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_permission WHERE active=1 AND permission_code IN ('auth.users.manage','auth.roles.manage','auth.handoff.finalize.scope.configure')")" == 3 ]]
    sale_mysql_root bk_auth >/dev/null <<'SQL'
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
DELETE p FROM auth_role_permission p JOIN auth_role r ON r.id=p.role_id
 WHERE r.role_code='PLATFORM_ADMIN' AND p.permission_code NOT IN ('auth.users.manage','auth.roles.manage','auth.handoff.finalize.scope.configure');
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p
 ON p.permission_code IN ('auth.users.manage','auth.roles.manage','auth.handoff.finalize.scope.configure') AND p.active=1
 WHERE r.role_code='PLATFORM_ADMIN' AND r.active=1 AND r.deleted=0
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
INSERT INTO auth_user_role(user_id,role_id)
 SELECT u.id,r.id FROM user_account u CROSS JOIN auth_role r
 WHERE u.id=101 AND u.username='pilot-admin' AND u.tenant_code='rehearsal' AND r.role_code='PLATFORM_ADMIN';
UPDATE user_account SET business_admin=0 WHERE id=101 AND username='pilot-admin' AND tenant_code='rehearsal';
UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1 AND role_only_mode=0
 AND (SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id
       WHERE g.user_id=101 AND g.active=1 AND r.role_code='PLATFORM_ADMIN')=1;
COMMIT;
SQL
    [[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT((SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      ':',(SELECT GROUP_CONCAT(p.permission_code ORDER BY p.permission_code) FROM auth_role_permission p
      JOIN auth_role r ON r.id=p.role_id WHERE r.role_code='PLATFORM_ADMIN'),
      ':',(SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id
      JOIN user_account u ON u.id=g.user_id WHERE r.role_code='PLATFORM_ADMIN' AND g.active=1 AND u.id=101 AND u.business_admin=0))")" == '1:auth.handoff.finalize.scope.configure,auth.roles.manage,auth.users.manage:1' ]]
    : > "$w/customer-role11-native"
    echo CUSTOMER_ROLE11_NATIVE_CURRENT_SYNTHETIC_ROLE_ONLY_HR_CONFIG_EXACT_OK
}

customer_role11_assert_physical(){
    local actor=$1 broker=$2 version=$3 stage=$4 buyer
    buyer="$(python3 -c 'import json,sys; value=json.load(open(sys.argv[1]))["buyer"]; assert type(value) is int and value>0; print(value)' "$w/hr-full-data")"
    [[ "$buyer" =~ ^[0-9]{1,18}$ && "$actor:$broker:$version" =~ ^[0-9]+:[0-9]+:[0-9]+$ ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile p JOIN customer_profile_role r ON r.profile_id=p.id
      JOIN customer_profile_original_store o ON o.profile_id=p.id
      WHERE p.id=$buyer AND p.deleted=0 AND p.profile_type='CUSTOMER' AND r.role_code='CUSTOMER'
        AND p.owner_user_id=$actor AND r.owner_user_id=$actor AND p.broker_id=$broker AND r.broker_id=$broker
        AND r.role_version=$version AND r.source_kind='SIGNED_CREATE' AND r.created_by_user_id=103
        AND o.company_id=50 AND o.store_org_id=881 AND o.initial_owner_user_id=103 AND o.initial_broker_id=401")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_role WHERE profile_id=$buyer")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-single-profile-role.sql")" == 1 ]]
    echo "CUSTOMER_ROLE11_NATIVE_PHYSICAL_EXACT_ROLE_ORIGINAL_STORE_CREATOR_OK $stage"
}
