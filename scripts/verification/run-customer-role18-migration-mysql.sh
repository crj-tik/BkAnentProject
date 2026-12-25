#!/usr/bin/env bash
# 独占原生旧308→310/repeat，保持原咨询和人员事实，不补造首位。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"; p="$root/scripts/verification"; umask 077
[[ "${BK_CUSTOMER_ROLE18_MIGRATION_ONLY:-0}" == 1 ]] || exit 64
if ps -eo comm= | grep -qx mysqld; then exit 65; fi
w="$(mktemp -d /tmp/bk-customer-role18.XXXXXXXX)"
logs="${BK_CUSTOMER_ROLE18_MIGRATION_LOGDIR:-$(mktemp -d /tmp/bk-role18-logs.XXXXXXXX)}"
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
[[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_customer' AND table_name IN('customer_buyer_source_confirmation','customer_buyer_project_inquiry','customer_buyer_project_relationship')")" == 0 ]]
sale_mysql_root bk_customer <<'SQL' >/dev/null
INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted)
VALUES(99181,'CUSTOMER','旧合成买方十八','+12025550181',99101,98101,0);
INSERT INTO customer_person(person_id,anchor_profile_id,name,mobile,observed_ms)
VALUES('00000000-0000-4000-8000-000000009181',99181,'旧合成买方十八','+12025550181',1);
INSERT INTO customer_person_source(profile_id,provisional_person_id,person_id,role_code)
VALUES(99181,'00000000-0000-4000-8000-000000009181','00000000-0000-4000-8000-000000009181','CUSTOMER');
INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,inquiry_channel,inquiry_content,status,validation_state,checked_listing_version,deleted)
VALUES(99181,99181,99182,98101,99101,'PHONE','旧合成资料无实际项目证明','OPEN','CONFIRMED','5',0);
SQL
snapshot(){
    sale_mysql_root bk_customer -e "SELECT * FROM customer_profile ORDER BY id; SELECT * FROM customer_profile_role ORDER BY profile_id,role_code;
        SELECT * FROM customer_person_source ORDER BY profile_id; SELECT * FROM customer_identity_attestation ORDER BY profile_id;
        SELECT * FROM customer_listing_inquiry ORDER BY id; SELECT * FROM customer_inquiry_command_receipt ORDER BY actor_user_id,request_id" | sha256sum | cut -d' ' -f1
}
snapshot > "$w/original-digests"
managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
         BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
         MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
"${managed[@]}" > "$logs/3170-3180-upgrade.log" 2>&1
grep -Fx 'Verified customer-buyer-source-confirmation-20261225-v1' "$logs/3170-3180-upgrade.log" >/dev/null
grep -Fx 'Verified customer-buyer-project-attribution-20261225-v1' "$logs/3170-3180-upgrade.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
for tbl in customer_buyer_source_confirmation customer_buyer_project_inquiry customer_buyer_project_relationship; do
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM $tbl")" == 0 ]]
done
"${managed[@]}" > "$logs/3170-3180-repeat.log" 2>&1
grep -Fx 'Verified previously applied customer-buyer-source-confirmation-20261225-v1' "$logs/3170-3180-repeat.log" >/dev/null
grep -Fx 'Verified previously applied customer-buyer-project-attribution-20261225-v1' "$logs/3170-3180-repeat.log" >/dev/null
diff -q "$w/original-digests" <(snapshot)
[[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-buyer-source-confirmation.sql")" == 1 ]]
[[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-buyer-project-attribution.sql")" == 1 ]]
echo CUSTOMER_ROLE18_NATIVE_MANAGED_308_TO_310_REPEAT_OLD_INQUIRY_AND_SOURCE_NO_GUESSED_FIRST_OK
