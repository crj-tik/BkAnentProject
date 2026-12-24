#!/usr/bin/env bash
# 独占原生旧305→306/repeat：旧普通源限定真角色，两独立合成人未核证，不造历史正式身份证。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"; p="$root/scripts/verification"; umask 077
[[ "${BK_CUSTOMER_ROLE16_MIGRATION_ONLY:-0}" == 1 ]] || exit 64
if ps -eo comm= | grep -qx mysqld; then exit 65; fi
w="$(mktemp -d /tmp/bk-customer-role16.XXXXXXXX)"
logs="${BK_CUSTOMER_ROLE16_MIGRATION_LOGDIR:-$(mktemp -d /tmp/bk-role16-logs.XXXXXXXX)}"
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
[[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM information_schema.VIEWS WHERE table_schema='bk_customer' AND table_name='customer_person_role'")" == 0 ]]
# 精确旧结构的未核实普通档案和人员源关系测试夹具；不假称正常 API 验证过身份。
sale_mysql_root bk_customer <<'SQL' >/dev/null
INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted)
VALUES (99161,'OWNER','旧合成甲','+12025550161',99101,98101,0),
       (99162,'CUSTOMER','旧合成乙','+12025550161',99102,98102,0);
INSERT INTO customer_person(person_id,anchor_profile_id,name,mobile,observed_ms)
VALUES('00000000-0000-4000-8000-000000009161',99161,'旧合成甲','+12025550161',1),
      ('00000000-0000-4000-8000-000000009162',99162,'旧合成乙','+12025550161',1);
INSERT INTO customer_person_source(profile_id,provisional_person_id,person_id,role_code)
VALUES(99161,'00000000-0000-4000-8000-000000009161','00000000-0000-4000-8000-000000009161','OWNER'),
      (99162,'00000000-0000-4000-8000-000000009162','00000000-0000-4000-8000-000000009162','CUSTOMER');
SQL
snapshot(){
    sale_mysql_root bk_customer -e "SELECT * FROM customer_profile ORDER BY id; SELECT * FROM customer_profile_role ORDER BY profile_id,role_code;
        SELECT * FROM customer_person ORDER BY person_id; SELECT * FROM customer_person_source ORDER BY profile_id;
        SELECT * FROM customer_person_identity ORDER BY person_id; SELECT * FROM customer_identity_attestation ORDER BY profile_id;
        SELECT * FROM customer_person_registration_receipt ORDER BY actor_user_id,request_id" | sha256sum | cut -d' ' -f1
}
snapshot > "$w/original-digests"
managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
         BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
         MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
"${managed[@]}" > "$logs/3140-upgrade.log" 2>&1
grep -Fx 'Verified customer-person-role-projection-20261225-v1' "$logs/3140-upgrade.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
[[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT(COUNT(*),':',COUNT(DISTINCT person_id)) FROM customer_person_role")" == 2:2 ]]
[[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_person_identity")" == 0 ]]
sale_mysql_root bk_customer -e "SELECT * FROM customer_person_role ORDER BY person_id,role_code" | sha256sum | cut -d' ' -f1 > "$w/role-digest"
"${managed[@]}" > "$logs/3140-repeat.log" 2>&1
grep -Fx 'Verified previously applied customer-person-role-projection-20261225-v1' "$logs/3140-repeat.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
diff -q "$w/role-digest" <(sale_mysql_root bk_customer -e "SELECT * FROM customer_person_role ORDER BY person_id,role_code" | sha256sum | cut -d' ' -f1)
[[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-person-role-projection.sql")" == 1 ]]
echo CUSTOMER_ROLE16_NATIVE_MANAGED_305_TO_306_REPEAT_ROLE_SET_OLD_ROWS_AND_NO_GUESSED_PROOF_OK
