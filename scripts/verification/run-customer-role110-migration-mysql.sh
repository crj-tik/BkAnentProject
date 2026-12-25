#!/usr/bin/env bash
# 独占旧312→314真实迁移：旧档/咨询的未知项目不推断，不为历史造当前分配或授权。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"; p="$root/scripts/verification"; umask 077
[[ "${BK_CUSTOMER_ROLE110_MIGRATION_ONLY:-0}" == 1 ]] || exit 64
if ps -eo comm= | grep -qx mysqld; then exit 65; fi
w="$(mktemp -d /tmp/bk-customer-role110.XXXXXXXX)"
logs="${BK_CUSTOMER_ROLE110_MIGRATION_LOGDIR:-$(mktemp -d /tmp/bk-role110-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup(){ if [[ -n "$sale_mysql_pid" ]]; then kill "$sale_mysql_pid" 2>/dev/null || true; wait "$sale_mysql_pid" 2>/dev/null || true; fi; rm -rf -- "$w"; }
trap cleanup EXIT
native_listing=false; native_customer=false; native_auth=true; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
[[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_customer' AND table_name IN('customer_buyer_project_current','customer_buyer_project_transfer')")" == 0 ]]
[[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_permission WHERE permission_code='customer.buyer.project.transfer'")" == 0 ]]
sale_mysql_root bk_customer <<'SQL' >/dev/null
INSERT INTO customer_profile(id,profile_type,name,mobile,owner_user_id,broker_id,deleted)
VALUES(99201,'CUSTOMER','旧合成未证实客源二十','+12025550201',99101,98101,0);
INSERT INTO customer_person(person_id,anchor_profile_id,name,mobile,observed_ms)
VALUES('00000000-0000-4000-8000-000000009201',99201,'旧合成未证实客源二十','+12025550201',1);
INSERT INTO customer_person_source(profile_id,provisional_person_id,person_id,role_code)
VALUES(99201,'00000000-0000-4000-8000-000000009201','00000000-0000-4000-8000-000000009201','CUSTOMER');
INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,inquiry_channel,inquiry_content,status,validation_state,checked_listing_version,deleted)
VALUES(99201,99201,99202,98101,99101,'PHONE','旧合成原咨询项目未获证','OPEN','CONFIRMED','5',0);
INSERT INTO customer_buyer_project_inquiry(inquiry_id,initial_state,attribution_state,source_profile_id,actor_user_id,broker_id,listing_id,listing_version,command_hash)
VALUES(99201,'UNVERIFIED_BUYER','UNVERIFIED_BUYER',99201,99101,98101,99202,'5',REPEAT('a',64));
-- 仅旧物理表兼容夹具；本轮不启动应用、不签发、不冒认正式已生效业务案。
INSERT INTO customer_hr_case_effect(case_ref,version_no,target_digest,decision_digest,source_digest,receipt_id)
VALUES('00000000-0000-4000-8000-000000009201',1,REPEAT('a',64),REPEAT('b',64),REPEAT('c',64),REPEAT('d',64));
INSERT INTO customer_hr_case_fence(case_ref,version_no,resource_kind,resource_id,original_owner,original_broker,next_owner,next_broker)
VALUES('00000000-0000-4000-8000-000000009201',1,'PROFILE',99201,99101,98101,99102,98102);
INSERT INTO customer_hr_case_prepared(case_ref,version_no,target_digest,approved_digest,source_digest,local_rows_digest,receipt_id)
VALUES('00000000-0000-4000-8000-000000009201',1,REPEAT('a',64),REPEAT('b',64),REPEAT('c',64),REPEAT('f',64),REPEAT('e',64));
INSERT INTO customer_hr_case_reservation(resource_kind,resource_id,case_ref,version_no)
VALUES('INQUIRY',99201,'00000000-0000-4000-8000-000000009201',1);

SQL
snapshot(){
    {
       sale_mysql_root bk_customer -e "SELECT * FROM customer_profile ORDER BY id; SELECT * FROM customer_person ORDER BY person_id;
          SELECT * FROM customer_person_source ORDER BY profile_id; SELECT * FROM customer_profile_role ORDER BY profile_id,role_code;
          SELECT * FROM customer_listing_inquiry ORDER BY id; SELECT * FROM customer_buyer_project_inquiry ORDER BY inquiry_id;
          SELECT * FROM customer_buyer_project_relationship ORDER BY person_id,project_key;
          SELECT * FROM customer_hr_case_effect ORDER BY case_ref,version_no; SELECT * FROM customer_hr_case_fence ORDER BY case_ref,version_no,resource_kind,resource_id;
          SELECT * FROM customer_hr_case_prepared ORDER BY case_ref,version_no; SELECT * FROM customer_hr_case_reservation ORDER BY resource_kind,resource_id";
       sale_mysql_root bk_auth -e "SELECT * FROM auth_role_permission ORDER BY role_id,permission_code";
    } | sha256sum | cut -d' ' -f1
}
snapshot > "$w/original-digests"
managed=(env -i PATH="$w/mysql-bin:/usr/bin:/bin" HOME="$w/mysql-home" LD_LIBRARY_PATH="$mysql_aio"
         BK_LOCAL_MYSQL_BIN="$mysql_base/bin/mysql" BK_LOCAL_MYSQL_PORT="$mysql_port" BK_INIT_ROOT="$root"
         MYSQL_ROOT_PASSWORD="$mysql_root_pw" bash "$root/scripts/deploy/run-init-manifest.sh" --mode upgrade)
"${managed[@]}" > "$logs/3210-3220-upgrade.log" 2>&1
for v in customer-buyer-project-transfer-20261225-v1 customer-buyer-project-transfer-auth-20261225-v1; do grep -Fx "Verified $v" "$logs/3210-3220-upgrade.log" >/dev/null; done
diff -q "$w/original-digests" <(snapshot)
"${managed[@]}" > "$logs/3210-3220-repeat.log" 2>&1
for v in customer-buyer-project-transfer-20261225-v1 customer-buyer-project-transfer-auth-20261225-v1; do grep -Fx "Verified previously applied $v" "$logs/3210-3220-repeat.log" >/dev/null; done
diff -q "$w/original-digests" <(snapshot)
[[ "$(sale_mysql_root bk_customer < "$root/docker/mysql/checks/customer-buyer-project-transfer.sql")" == 1 ]]
[[ "$(sale_mysql_root bk_auth < "$root/docker/mysql/checks/customer-buyer-project-transfer-auth.sql")" == 1 ]]
for tbl in customer_buyer_project_current customer_buyer_project_transfer; do [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM $tbl")" == 0 ]]; done
[[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_role_permission WHERE permission_code='customer.buyer.project.transfer'")" == 0 ]]
echo CUSTOMER_ROLE110_NATIVE_MANAGED_312_TO_314_REPEAT_NO_GUESSED_ASSIGNMENT_NO_DEFAULT_GRANT_OK
