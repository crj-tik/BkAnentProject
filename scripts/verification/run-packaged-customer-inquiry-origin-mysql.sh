#!/usr/bin/env bash
# 新咨询的原来源受管冷读，合成原账，不启动应用或外部服务。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
p="$root/scripts/verification"
umask 077
if ps -eo comm= | grep -qx mysqld; then echo '已有本地 MySQL，不启动第二套'; exit 5; fi
w="$(mktemp -d /tmp/bk-inquiry-origin-native.XXXXXXXX)"
logs="${BK_INQUIRY_ORIGIN_LOGDIR:-$(mktemp -d /tmp/bk-inquiry-origin-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup() {
    if [[ -n "$sale_mysql_pid" ]]; then
        "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$mysql_port" -uroot shutdown >/dev/null 2>&1 || kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" || true
    fi
    rm -rf -- "$w"
}
trap cleanup EXIT
native_listing=false; native_customer=true; native_auth=false; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
[[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_day_store_origin')" == 0 ]]
sale_mysql_root bk_customer <<'SQL'
START TRANSACTION;
INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,status,validation_state,checked_listing_version,deleted)
VALUES (91101,90001,92001,41,123,'OPEN','CONFIRMED','5',0),(91102,90002,92002,41,123,'OPEN','CONFIRMED','5',0);
INSERT INTO customer_inquiry_command_receipt(actor_user_id,operation,request_id,request_hash,inquiry_id,status)
VALUES (123,'customer.inquiry.create','new-inquiry-fixture',UNHEX(REPEAT('11',32)),91101,'COMPLETED');
INSERT INTO customer_inquiry_day_store_origin
  (inquiry_id,listing_id,listing_version,command_digest,business_date,company_id,actor_user_id,broker_id,
  attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
  current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,
  command_id,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
VALUES (91101,92001,'5',REPEAT('11',32),'2026-12-15',50,123,41,71,881,1881,1,72,882,1882,1,
  'new-inquiry-fixture',REPEAT('22',32),REPEAT('33',32),REPEAT('44',32),5);
COMMIT;
SQL
refuse() {
    local code="$1"; shift
    if sale_mysql_root bk_customer -e "$*" >"$logs/constraint.log" 2>&1; then echo '错误范围本应拒绝'; return 1; fi
    grep -Eq "$code" "$logs/constraint.log"
}
refuse '1452' 'UPDATE customer_inquiry_day_store_origin SET inquiry_id=999999 WHERE inquiry_id=91101'
refuse '3819' 'UPDATE customer_inquiry_day_store_origin SET attributed_mapping_version=0 WHERE inquiry_id=91101'
refuse '1062' 'INSERT INTO customer_inquiry_day_store_origin SELECT * FROM customer_inquiry_day_store_origin'
restart_sale_mysql
[[ "$(sale_mysql_root bk_customer -e "SELECT CONCAT_WS('|',o.inquiry_id,o.listing_version,o.attributed_store_business_id,o.current_store_business_id)
 FROM customer_inquiry_day_store_origin o JOIN customer_listing_inquiry i ON i.id=o.inquiry_id AND i.owner_user_id=o.actor_user_id
 AND i.listing_id=o.listing_id AND i.checked_listing_version=o.listing_version JOIN customer_inquiry_command_receipt r
 ON r.inquiry_id=i.id AND r.actor_user_id=o.actor_user_id AND r.operation='customer.inquiry.create' AND r.request_id=o.command_id
 AND LOWER(HEX(r.request_hash))=o.command_digest")" == '91101|5|1881|1882' ]]
[[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_listing_inquiry i LEFT JOIN customer_inquiry_day_store_origin o ON o.inquiry_id=i.id WHERE i.id=91102 AND o.inquiry_id IS NULL')" == 1 ]]
echo CUSTOMER_INQUIRY_DAY_STORE_NATIVE_2410_COLD_NO_BACKFILL_OK
