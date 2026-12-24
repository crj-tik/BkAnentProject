# 仅本轮真实匹配所需四应用及独占MySQL、Redis。不启动Agent、营销、MQ或语义检索。
customer_match12_prepare(){
    [[ "$mode" == --source-only && "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-single-profile-role.sql")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile')" == 0 ]]
    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_info')" == 0 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT((SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      ':',(SELECT COUNT(*) FROM auth_role WHERE role_code='PLATFORM_ADMIN' AND active=1 AND deleted=0 AND assignable=0),
      ':',(SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id WHERE r.role_code='PLATFORM_ADMIN'),
      ':',(SELECT COUNT(*) FROM user_account u JOIN auth_user_authorization_state s ON s.user_id=u.id
          WHERE u.id=101 AND u.username='pilot-admin' AND u.tenant_code='rehearsal' AND u.deleted=0
            AND u.account_status='ACTIVE' AND s.status='ACTIVE'))")" == 0:1:0:1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_permission WHERE active=1 AND permission_code IN ('auth.users.manage','auth.roles.manage','customer.read.all','customer.match.all')")" == 4 ]]
    sale_mysql_root bk_auth >/dev/null <<'SQL'
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
DELETE p FROM auth_role_permission p JOIN auth_role r ON r.id=p.role_id
 WHERE r.role_code='PLATFORM_ADMIN' AND p.permission_code NOT IN ('auth.users.manage','auth.roles.manage');
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT r.id,p.permission_code FROM auth_role r JOIN auth_permission p
 ON p.permission_code IN ('auth.users.manage','auth.roles.manage') AND p.active=1
 WHERE r.role_code='PLATFORM_ADMIN' AND r.active=1 AND r.deleted=0
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
INSERT INTO auth_user_role(user_id,role_id)
 SELECT u.id,r.id FROM user_account u CROSS JOIN auth_role r
 WHERE u.id=101 AND u.username='pilot-admin' AND u.tenant_code='rehearsal' AND r.role_code='PLATFORM_ADMIN';
UPDATE user_account SET business_admin=0 WHERE id=101 AND username='pilot-admin' AND tenant_code='rehearsal';
UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1 AND role_only_mode=0
 AND (SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id
       WHERE g.user_id=101 AND g.active=1 AND r.role_code='PLATFORM_ADMIN')=1;
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id)
 VALUES(881,'MATCH12_QA_STORE','合成匹配同店','STORE',50,1881);
COMMIT;
SQL
    [[ "$(sale_mysql_root bk_auth -e "SELECT CONCAT((SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1),
      ':',(SELECT GROUP_CONCAT(p.permission_code ORDER BY p.permission_code) FROM auth_role_permission p JOIN auth_role r ON r.id=p.role_id WHERE r.role_code='PLATFORM_ADMIN'),
      ':',(SELECT COUNT(*) FROM auth_user_role g JOIN auth_role r ON r.id=g.role_id JOIN user_account u ON u.id=g.user_id
        WHERE r.role_code='PLATFORM_ADMIN' AND g.active=1 AND u.id=101 AND u.business_admin=0))")" == '1:auth.roles.manage,auth.users.manage:1' ]]
    # 单一明确合成旧无公司证据夹具；不作为真实建档或受权回填，且不生成任何原公司事实。
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,preferred_area,preferred_layout,budget_min,budget_max,deleted)
 VALUES(70041,'CUSTOMER','合成未知原公司旧档','00000007041',103,401,'匹配隔离甲区','2室',100,100,0);
SQL
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_role WHERE profile_id=70041 AND role_code='CUSTOMER' AND owner_user_id=103 AND broker_id=401 AND created_by_user_id IS NULL")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT (SELECT COUNT(*) FROM customer_profile_creation_origin WHERE profile_id=70041)+(SELECT COUNT(*) FROM customer_profile_original_store WHERE profile_id=70041)")" == 0 ]]
    printf 'DISPOSABLE_CUSTOMER_MATCH12\n' > "$w/customer-match12-isolated"
    echo CUSTOMER_MATCH12_NATIVE_PURE_ROLE_EXACT_MANAGEMENT_AND_UNKNOWN_LEGACY_FIXTURE_OK
}
customer_match12_redis(){
    [[ -f "$w/customer-match12-isolated" ]]
    redis_input="${BK_SALE_REDIS_SERVER:?指定本机已验签 Redis 可执行文件}"
    redis_bin="$(realpath "$(dirname "$redis_input")")/$(basename "$redis_input")"
    [[ -x "$redis_bin" && -f "$redis_bin" && "$(basename "$redis_bin")" == redis-server ]]
    redis_writer="$(openssl rand -hex 32)"
    redis_reader="$(openssl rand -hex 32)"
    cat > "$w/redis.conf" <<REDIS
bind 127.0.0.1
port $redisport
protected-mode yes
save ""
appendonly no
dir $w
user default off
user authz-writer on >$redis_writer ~authz:*:head ~authz:*:snapshot:* ~authz:*:fence ~authz:{active}:actors &authz:versions +eval +evalsha +time +hmget +get +exists +set +expireat +hset +zremrangebyscore +zscore +zcard +zadd +expire +zrange +publish +ping +hello +client|setname
user agent-authz-reader on >$redis_reader ~authz:*:head &authz:versions +get +mget +subscribe +unsubscribe +ping +hello +client|setname
REDIS
    start_sale_redis warm
    cat > "$w/auth-redis.yaml" <<YML
    redis:
      enabled: true
      protected-writer-configured: true
      host: 127.0.0.1
      port: $redisport
      username: authz-writer
      password: $redis_writer
      tls: false
YML
    # 授权发布必须使用本轮同一个已登记的 Auth 服务身份，不额外登记调用方或启动 A2A。
    cat > "$w/auth-a2a.yaml" <<YML
  a2a:
    response-key-id: auth-rehearsal
    response-private-key-file: $w/auth.pem
YML
}
customer_match12_verify(){
    [[ -f "$w/customer-match12-isolated" && "${#app_names[@]}" == 4 ]]
    python3 "$p/packaged-customer-match12-native.py" "$gwport" "$w" | tee -a "$logs/result.log"
    local buyer no_store owner listing_id
    read -r buyer no_store owner listing_id < <(python3 -c 'import json,sys; w=json.load(open(sys.argv[1])); print(*(w[k] for k in ("buyer","noStore","owner","listing")))' "$w/customer-match12-witness.json")
    for id in "$buyer" "$no_store" "$owner" "$listing_id"; do [[ "$id" =~ ^[1-9][0-9]{0,17}$ ]]; done
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_role WHERE profile_id IN ($buyer,$no_store) AND role_code='CUSTOMER' AND owner_user_id=103 AND broker_id=401 AND role_version=1 AND source_kind='SIGNED_CREATE' AND created_by_user_id=103")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_creation_origin WHERE profile_id IN ($buyer,$no_store) AND company_id=50 AND actor_user_id=103")" == 2 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_original_store WHERE profile_id=$buyer AND company_id=50 AND store_org_id=881 AND initial_owner_user_id=103")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_original_store WHERE profile_id=$no_store")" == 0 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT (SELECT COUNT(*) FROM customer_profile_creation_origin WHERE profile_id=70041)+(SELECT COUNT(*) FROM customer_profile_original_store WHERE profile_id=70041)")" == 0 ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile_role WHERE profile_id=$owner AND role_code='OWNER' AND owner_user_id=103")" == 1 ]]
    [[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info WHERE id=$listing_id AND status='ON_SALE' AND owner_user_id=103 AND deleted=0")" == 1 ]]
    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_info')" == 1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code='customer.match.all' AND role_id IN (13,14)")" == 0 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT GROUP_CONCAT(p.permission_code ORDER BY p.permission_code) FROM auth_role_permission p JOIN auth_role r ON r.id=p.role_id WHERE r.role_code='PLATFORM_ADMIN'")" == 'auth.roles.manage,auth.users.manage' ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_org_membership m JOIN auth_org_unit d ON d.id=m.org_id
      JOIN auth_org_unit c ON d.parent_id=c.id WHERE m.user_id=101 AND m.status='ACTIVE' AND m.is_primary=1
      AND (m.valid_from IS NULL OR m.valid_from<=CURRENT_TIMESTAMP(6)) AND (m.valid_until IS NULL OR m.valid_until>CURRENT_TIMESTAMP(6))
      AND d.id=81 AND d.org_type='DEPARTMENT' AND d.status='ACTIVE' AND c.id=50 AND c.org_type='COMPANY'
      AND c.status='ACTIVE' AND c.parent_id IS NULL")" == 1 ]]
    [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_org_membership WHERE user_id=101 AND status='ACTIVE' AND is_primary=1
      AND (valid_from IS NULL OR valid_from<=CURRENT_TIMESTAMP(6)) AND (valid_until IS NULL OR valid_until>CURRENT_TIMESTAMP(6))")" == 1 ]]
    [[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-single-profile-role.sql")" == 1 ]]
    echo CUSTOMER_MATCH12_NATIVE_PHYSICAL_REAL_BUYER_ORIGINS_ROLE_LISTING_AND_NO_SYNTHETIC_SOURCE_BACKFILL_OK | tee -a "$logs/result.log"
}
