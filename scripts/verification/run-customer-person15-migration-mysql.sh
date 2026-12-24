#!/usr/bin/env bash
# 真正旧304→305与重复，合成旧普通档、旧原角色和未证身份不猜，独立数据库，不运行任何应用。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"; p="$root/scripts/verification"; umask 077
[[ "${BK_CUSTOMER_PERSON15_MIGRATION_ONLY:-0}" == 1 ]] || exit 64
if ps -eo comm= | grep -qx mysqld; then exit 65; fi
w="$(mktemp -d /tmp/bk-customer-person15.XXXXXXXX)"
logs="${BK_CUSTOMER_PERSON15_MIGRATION_LOGDIR:-$(mktemp -d /tmp/bk-person15-logs.XXXXXXXX)}"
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
[[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_customer' AND table_name IN ('customer_person','customer_person_source','customer_person_identity','customer_person_registration_receipt')")" == 0 ]]
sale_mysql_root bk_customer <<'SQL' >/dev/null
INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted)
VALUES (99151,'OWNER','旧合成人员','+12025550155',99101,98101,0),
       (99152,'CUSTOMER','旧合成人员','+12025550155',99102,98102,0),
       (99153,'CUSTOMER','未知合成人员','+12025550155',NULL,NULL,0);
SQL
snapshot(){
    sale_mysql_root bk_customer -e "SELECT * FROM customer_profile ORDER BY id; SELECT * FROM customer_profile_role ORDER BY profile_id,role_code;
        SELECT * FROM customer_profile_creation_origin ORDER BY profile_id; SELECT * FROM customer_profile_original_store ORDER BY profile_id;
        SELECT * FROM customer_identity_attestation ORDER BY profile_id" | sha256sum | cut -d' ' -f1
}
snapshot > "$w/original-digests"
managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
         BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
         MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
"${managed[@]}" > "$logs/3130-upgrade.log" 2>&1
grep -Fx 'Verified customer-person-registration-20261225-v1' "$logs/3130-upgrade.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
[[ "$(sale_mysql_root bk_customer -e 'SELECT CONCAT(COUNT(*),":",COUNT(DISTINCT person_id)) FROM customer_person_source')" == 3:3 ]]
[[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_person_identity')" == 0 ]]
[[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_person_registration_receipt')" == 0 ]]
person_snapshot(){
    sale_mysql_root bk_customer -e "SELECT * FROM customer_person ORDER BY anchor_profile_id; SELECT * FROM customer_person_source ORDER BY profile_id" | sha256sum | cut -d' ' -f1
}
person_snapshot > "$w/person-digests"
"${managed[@]}" > "$logs/3130-repeat.log" 2>&1
grep -Fx 'Verified previously applied customer-person-registration-20261225-v1' "$logs/3130-repeat.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
diff -q "$w/person-digests" <(person_snapshot)
[[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-person-registration.sql")" == 1 ]]
echo CUSTOMER_PERSON15_NATIVE_MANAGED_304_TO_305_REPEAT_ORIGINAL_SOURCES_AND_UNKNOWN_IDENTITY_PRESERVED_OK
