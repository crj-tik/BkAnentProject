#!/usr/bin/env bash
# 独占原生旧306→308/repeat，旧结构不明挂牌/原人员事实保持、不猜物理标识或首次归属。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"; p="$root/scripts/verification"; umask 077
[[ "${BK_CUSTOMER_ROLE17_MIGRATION_ONLY:-0}" == 1 ]] || exit 64
if ps -eo comm= | grep -qx mysqld; then exit 65; fi
w="$(mktemp -d /tmp/bk-customer-role17.XXXXXXXX)"
logs="${BK_CUSTOMER_ROLE17_MIGRATION_LOGDIR:-$(mktemp -d /tmp/bk-role17-logs.XXXXXXXX)}"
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
[[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='bk_listing' AND table_name='listing_info' AND column_name='physical_identity_key'")" == 0 ]]
[[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_customer' AND table_name='customer_owner_source_confirmation'")" == 0 ]]
# 两条真实旧结构的独立合成记录仅用于迁移；旧同名/同自由地址不能推断就是同一套物理屋。
sale_mysql_root bk_listing <<'SQL' >/dev/null
INSERT INTO listing_info(id,broker_id,owner_user_id,owner_customer_id,title,address,community_name,district_code,layout,area,total_price,status,version,deleted)
VALUES (99171,98101,99101,NULL,'旧合成甲','同一旧文字地址','旧小区','440106','2室',70,100,'OFFLINE',7,0),
       (99172,98102,99102,NULL,'旧合成乙','同一旧文字地址','旧小区','440106','2室',70,110,'ON_SALE',8,0);
SQL
sale_mysql_root bk_customer <<'SQL' >/dev/null
INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted)
VALUES(99171,'OWNER','旧合成业主十七','+12025550171',99101,98101,0);
INSERT INTO customer_person(person_id,anchor_profile_id,name,mobile,observed_ms)
VALUES('00000000-0000-4000-8000-000000009171',99171,'旧合成业主十七','+12025550171',1);
INSERT INTO customer_person_source(profile_id,provisional_person_id,person_id,role_code)
VALUES(99171,'00000000-0000-4000-8000-000000009171','00000000-0000-4000-8000-000000009171','OWNER');
SQL
snapshot(){
    { sale_mysql_root bk_listing -e 'SELECT id,broker_id,owner_user_id,owner_customer_id,title,address,community_name,district_code,layout,area,total_price,status,version,deleted,created_at,updated_at FROM listing_info ORDER BY id';
      sale_mysql_root bk_customer -e 'SELECT * FROM customer_profile ORDER BY id; SELECT * FROM customer_profile_role ORDER BY profile_id,role_code; SELECT * FROM customer_person_source ORDER BY profile_id; SELECT * FROM customer_identity_attestation ORDER BY profile_id'; } | sha256sum | cut -d' ' -f1
}
snapshot > "$w/original-digests"
managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
         BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
         MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
"${managed[@]}" > "$logs/3150-3160-upgrade.log" 2>&1
grep -Fx 'Verified customer-owner-source-confirmation-20261225-v1' "$logs/3150-3160-upgrade.log" >/dev/null
grep -Fx 'Verified listing-physical-identity-20261225-v1' "$logs/3150-3160-upgrade.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
[[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_info WHERE id IN(99171,99172) AND physical_identity_key IS NULL AND physical_address_guard_key IS NULL AND seller_first_actor IS NULL")" == 2 ]]
[[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_owner_source_confirmation")" == 0 ]]
"${managed[@]}" > "$logs/3150-3160-repeat.log" 2>&1
grep -Fx 'Verified previously applied customer-owner-source-confirmation-20261225-v1' "$logs/3150-3160-repeat.log" >/dev/null
grep -Fx 'Verified previously applied listing-physical-identity-20261225-v1' "$logs/3150-3160-repeat.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
[[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-owner-source-confirmation.sql")" == 1 ]]
[[ "$(sale_mysql_root bk_listing < "$root/docker/mysql/checks/listing-physical-identity.sql")" == 1 ]]
echo CUSTOMER_ROLE17_NATIVE_MANAGED_306_TO_308_REPEAT_UNCHANGED_UNKNOWN_ORIGINAL_FACTS_OK
