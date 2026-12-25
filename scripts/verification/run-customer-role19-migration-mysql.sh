#!/usr/bin/env bash
# 独占旧310→312真实迁移：原始联系方式与权限授予不猜、不改。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"; p="$root/scripts/verification"; umask 077
[[ "${BK_CUSTOMER_ROLE19_MIGRATION_ONLY:-0}" == 1 ]] || exit 64
if ps -eo comm= | grep -qx mysqld; then exit 65; fi
w="$(mktemp -d /tmp/bk-customer-role19.XXXXXXXX)"
logs="${BK_CUSTOMER_ROLE19_MIGRATION_LOGDIR:-$(mktemp -d /tmp/bk-role19-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup(){ if [[ -n "$sale_mysql_pid" ]]; then kill "$sale_mysql_pid" 2>/dev/null || true; wait "$sale_mysql_pid" 2>/dev/null || true; fi; rm -rf -- "$w"; }
trap cleanup EXIT
native_listing=false; native_customer=false; native_auth=true; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
[[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_customer' AND table_name IN('customer_person_shared_contact','customer_person_shared_contact_change')")" == 0 ]]
[[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_permission WHERE permission_code IN('customer.owner.contact.update.own','customer.owner.contact.update.all')")" == 0 ]]
sale_mysql_root bk_customer <<'SQL' >/dev/null
INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted)
VALUES(99191,'OWNER','旧合成业主十九','+12025550181',99101,98101,0),
      (99192,'OWNER','旧合成业主十九','+12025550182',99102,98102,0);
INSERT INTO customer_person(person_id,anchor_profile_id,name,mobile,observed_ms)
VALUES('00000000-0000-4000-8000-000000009191',99191,'旧合成业主十九','+12025550181',1),
      ('00000000-0000-4000-8000-000000009192',99192,'旧合成业主十九','+12025550182',1);
INSERT INTO customer_person_source(profile_id,provisional_person_id,person_id,role_code)
VALUES(99191,'00000000-0000-4000-8000-000000009191','00000000-0000-4000-8000-000000009191','OWNER'),
      (99192,'00000000-0000-4000-8000-000000009192','00000000-0000-4000-8000-000000009192','OWNER');
SQL
snapshot(){
    {
       sale_mysql_root bk_customer -e "SELECT * FROM customer_profile ORDER BY id; SELECT * FROM customer_person ORDER BY person_id;
          SELECT * FROM customer_person_source ORDER BY profile_id; SELECT * FROM customer_profile_role ORDER BY profile_id,role_code;
          SELECT * FROM customer_identity_attestation ORDER BY profile_id";
       sale_mysql_root bk_auth -e "SELECT * FROM auth_role_permission ORDER BY role_id,permission_code";
    } | sha256sum | cut -d' ' -f1
}
snapshot > "$w/original-digests"
managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
         BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
         MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
"${managed[@]}" > "$logs/3190-3200-upgrade.log" 2>&1
for v in customer-shared-owner-contact-20261225-v1 customer-shared-owner-contact-auth-20261225-v1; do grep -Fx "Verified $v" "$logs/3190-3200-upgrade.log" >/dev/null; done
diff -q "$w/original-digests" <(snapshot)
"${managed[@]}" > "$logs/3190-3200-repeat.log" 2>&1
for v in customer-shared-owner-contact-20261225-v1 customer-shared-owner-contact-auth-20261225-v1; do grep -Fx "Verified previously applied $v" "$logs/3190-3200-repeat.log" >/dev/null; done
diff -q "$w/original-digests" <(snapshot)
[[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-shared-owner-contact.sql")" == 1 ]]
[[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/customer-shared-owner-contact-auth.sql")" == 1 ]]
for tbl in customer_person_shared_contact customer_person_shared_contact_change; do [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM $tbl")" == 0 ]]; done
[[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code IN('customer.owner.contact.update.own','customer.owner.contact.update.all')")" == 0 ]]
echo CUSTOMER_ROLE19_NATIVE_MANAGED_310_TO_312_REPEAT_NO_GUESSED_CONTACT_NO_DEFAULT_GRANTS_OK
