#!/usr/bin/env bash
# 真正原303→304，原合成账号/经纪映射/客户历史全列不变，不运行任何应用。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"; p="$root/scripts/verification"; umask 077
[[ "${BK_CUSTOMER_MOBILE14_MIGRATION_ONLY:-0}" == 1 ]] || exit 64
if ps -eo comm= | grep -qx mysqld; then exit 65; fi
w="$(mktemp -d /tmp/bk-customer-mobile14.XXXXXXXX)"
logs="${BK_CUSTOMER_MOBILE14_MIGRATION_LOGDIR:-$(mktemp -d /tmp/bk-mobile14-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup(){
    if [[ -n "$sale_mysql_pid" ]]; then kill "$sale_mysql_pid" 2>/dev/null || true; wait "$sale_mysql_pid" 2>/dev/null || true; fi
    rm -rf -- "$w"
}
trap cleanup EXIT
native_listing=false; native_customer=false; native_auth=true; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
[[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_auth' AND table_name IN ('auth_broker_mobile','auth_broker_mobile_history')")" == 0 ]]
sale_mysql_root bk_auth <<'SQL' >/dev/null
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
VALUES (99141,'fixture-mobile14-old','!fixture-only-disabled!','旧合成经纪','BROKER','mobile14-fixture',0);
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (99141,'ACTIVE');
INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(99141,'BROKER',98141);
SQL
sale_mysql_root bk_customer <<'SQL' >/dev/null
INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted)
VALUES(99141,'OWNER','合成原业主','+12025550149',99141,98141,0),(99142,'OWNER','合成原业主另一','+12025550149',99141,98141,0);
SQL
snapshot(){
    sale_mysql_root bk_auth -e "SELECT * FROM user_account ORDER BY id; SELECT * FROM auth_user_business_identity ORDER BY user_id,identity_type;
           SELECT * FROM auth_user_authorization_state ORDER BY user_id; SELECT * FROM auth_authorization_audit ORDER BY audit_id" | sha256sum | cut -d' ' -f1
    sale_mysql_root bk_customer -e "SELECT * FROM customer_profile ORDER BY id; SELECT * FROM customer_profile_role ORDER BY profile_id,role_code" | sha256sum | cut -d' ' -f1
}
snapshot > "$w/original-digests"
managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
         BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
         MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
"${managed[@]}" > "$logs/3120-upgrade.log" 2>&1
grep -Fx 'Verified auth-broker-mobile-20261224-v1' "$logs/3120-upgrade.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
[[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_broker_mobile')" == 0 ]]
[[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_broker_mobile_history')" == 0 ]]
"${managed[@]}" > "$logs/3120-repeat.log" 2>&1
grep -Fx 'Verified previously applied auth-broker-mobile-20261224-v1' "$logs/3120-repeat.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
[[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/auth-broker-mobile.sql")" == 1 ]]
[[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_profile WHERE id IN (99141,99142) AND mobile='+12025550149'")" == 2 ]]
echo CUSTOMER_MOBILE14_NATIVE_MANAGED_303_TO_304_REPEAT_ORIGINAL_ROWS_AND_UNKNOWN_PHONE_PRESERVED_OK
