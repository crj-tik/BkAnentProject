#!/usr/bin/env bash
# 只验受管迁移和正式预约原账，不启动应用、不访问已交付的环境。
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$root"
p="$root/scripts/verification"
umask 077
if ps -eo comm= | grep -qx mysqld; then echo '已有本地 MySQL，不启动第二套'; exit 5; fi
w="$(mktemp -d /tmp/bk-formal-appointment-day.XXXXXXXX)"
logs="${BK_FORMAL_APPT_ORIGIN_LOGDIR:-$(mktemp -d /tmp/bk-formal-appointment-logs.XXXXXXXX)}"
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
native_listing=true; native_customer=false; native_auth=false; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
[[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment_day_store_origin')" == 0 ]]
sale_mysql_root bk_listing <<'SQL'
START TRANSACTION;
INSERT INTO listing_info(id,broker_id,title,address,layout,area,total_price,status,owner_user_id,owner_customer_id,version)
VALUES (91111,41,'合成','合成','合成',90,1000,'ON_SALE',123,12,5);
INSERT INTO listing_viewing_appointment(appointment_id,listing_id,listing_version,inquiry_id,buyer_id,
actor_user_id,broker_id,request_id,request_hash,planned_ms,created_ms,status)
VALUES ('appt-legacy',91111,5,18,8001,124,42,'old-appt',UNHEX(REPEAT('11',32)),999999,10,'SCHEDULED'),
       ('appt-new',91111,5,19,8002,123,41,'new-appt',UNHEX(REPEAT('22',32)),1999999,20,'SCHEDULED');
INSERT INTO listing_viewing_appointment_day_store_origin
(appointment_id,listing_id,listing_version,inquiry_id,planned_ms,command_id,command_digest,customer_evidence_digest,business_date,
company_id,actor_user_id,broker_id,attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
VALUES ('appt-new',91111,5,19,1999999,'new-appt',REPEAT('22',32),REPEAT('33',32),'2026-12-15',
        50,123,41,71,881,1881,1,72,882,1882,1,REPEAT('44',32),REPEAT('55',32),REPEAT('66',32),20);
COMMIT;
SQL
refuse() {
    local expected="$1"; shift
    if sale_mysql_root bk_listing -e "$*" >"$logs/deny.log" 2>&1; then return 1; fi
    grep -Eq "$expected" "$logs/deny.log"
}
refuse 1452 "UPDATE listing_viewing_appointment_day_store_origin SET appointment_id='not-exists' WHERE appointment_id='appt-new'"
refuse 3819 "UPDATE listing_viewing_appointment_day_store_origin SET attributed_mapping_version=0 WHERE appointment_id='appt-new'"
refuse 1062 'INSERT INTO listing_viewing_appointment_day_store_origin SELECT * FROM listing_viewing_appointment_day_store_origin'
restart_sale_mysql
[[ "$(sale_mysql_root bk_listing -e "SELECT CONCAT_WS('|',a.appointment_id,a.listing_version,a.inquiry_id,o.business_date,o.attributed_store_business_id,o.current_store_business_id)
FROM listing_viewing_appointment_day_store_origin o JOIN listing_viewing_appointment a ON a.appointment_id=o.appointment_id
  AND a.actor_user_id=o.actor_user_id AND a.broker_id=o.broker_id AND a.listing_id=o.listing_id AND a.listing_version=o.listing_version
  AND a.inquiry_id=o.inquiry_id AND a.planned_ms=o.planned_ms AND a.request_id=o.command_id
  AND LOWER(HEX(a.request_hash))=o.command_digest
WHERE a.status='SCHEDULED'")" == 'appt-new|5|19|2026-12-15|1881|1882' ]]
[[ "$(sale_mysql_root bk_listing -e "SELECT COUNT(*) FROM listing_viewing_appointment a LEFT JOIN listing_viewing_appointment_day_store_origin o
ON o.appointment_id=a.appointment_id WHERE a.appointment_id='appt-legacy' AND o.appointment_id IS NULL")" == 1 ]]
[[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_temporary_viewing_appointment')" == 0 ]]
echo 'FORMAL_VIEWING_APPOINTMENT_ORIGIN_NATIVE_2420_COLD_NO_BACKFILL_OK'
