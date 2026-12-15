#!/usr/bin/env bash
# 只消费独立合成案的真实 Auth/Marketing 签名；唯一 native MySQL 实例，不触站点。
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
root="$PWD"
p="$root/scripts/verification"
bridge="${BK_HANDOFF_REAL_CASE_BRIDGE:?需要独立案卷桥接目录}"
[[ -d "$bridge" ]] && ! ps -eo comm= | grep -qx mysqld
w="$(mktemp -d /tmp/bk-customer-case-mysql.XXXXXXXX)"
logs="${BK_INQUIRY_ORIGIN_LOGDIR:-$(mktemp -d /tmp/bk-customer-case-logs.XXXXXXXX)}"
mkdir -p "$logs"
sale_mysql_pid=
listing_reader_pid=
cleanup() {
    if [[ -n "$listing_reader_pid" ]]; then kill "$listing_reader_pid" 2>/dev/null || true; wait "$listing_reader_pid" || true; fi
    if [[ -n "$sale_mysql_pid" ]]; then
        "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$mysql_port" -uroot shutdown >/dev/null 2>&1 || kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" || true
    fi
    rm -rf -- "$w"
}
trap cleanup EXIT
joint="${BK_HANDOFF_JOINT_CASE:-0}"
native_listing=false; native_customer=true; native_auth=false; native_internal=false
if [[ "$joint" == 1 ]]; then native_listing=true; fi
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
jar_bin="${JAVA_HOME:+$JAVA_HOME/bin/}jar"
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
jar="$PWD/customer-service/target/customer-service-1.0.0-SNAPSHOT.jar"
(cd "$w"; "$jar_bin" xf "$jar" BOOT-INF/classes BOOT-INF/lib)
cp="$w/BOOT-INF/classes:$w/BOOT-INF/lib/*"
mkdir "$w/classes"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$cp" -d "$w/classes" "$p/fixtures/PackagedCustomerHandoffInquiryCase.java"
if [[ "$joint" == 1 ]]; then
    listingCp="$w/classes:$root/listing-master-service/target/classes:$w/BOOT-INF/lib/*"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$listingCp" -d "$w/classes" "$p/fixtures/PackagedOpenMaterialsInventory.java"
fi
printf "%s\n" ready > "$bridge/customer-case-mysql-ready"
for _ in $(seq 1 1200); do
    [[ ! -f "$bridge/customer-case-store-basis" ]] || break
    sleep .1
done
read -r membership day < "$bridge/customer-case-store-basis"
[[ "$membership" =~ ^[1-9][0-9]*$ && "$day" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]]
source_listing=92001
if [[ "$joint" == 1 ]]; then source_listing=91101; fi
sale_mysql_root bk_customer <<SQL
START TRANSACTION;
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted) VALUES
    (90001,'CUSTOMER','原客户私密合成','00000000001',41,1,0),(90002,'CUSTOMER','另一合成客户','00000000002',41,1,0);
INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,status,validation_state,checked_listing_version,deleted)
VALUES (99101,90001,$source_listing,41,1,'OPEN','CONFIRMED','5',0),(99102,90002,92002,41,1,'OPEN','CONFIRMED','5',0);
INSERT INTO customer_inquiry_command_receipt(actor_user_id,operation,request_id,request_hash,inquiry_id,status)
VALUES (1,'customer.inquiry.create','new-inquiry-fixture',UNHEX(REPEAT('11',32)),99101,'COMPLETED');
INSERT INTO customer_inquiry_day_store_origin
  (inquiry_id,listing_id,listing_version,command_digest,business_date,company_id,actor_user_id,broker_id,
  attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
  current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,
  command_id,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
VALUES (99101,$source_listing,'5',REPEAT('11',32),'$day',100,1,41,$membership,101,501,1,72,102,502,1,
  'new-inquiry-fixture',REPEAT('22',32),REPEAT('33',32),REPEAT('44',32),5);
COMMIT;
SQL
run_customer() {
    BK_CASE_CUSTOMER_READ_PW="$customer_read_pw" "$java_bin" -cp "$w/classes:$cp" \
        com.bkanent.customer.service.PackagedCustomerHandoffInquiryCase "$bridge" "$customerdb" "$1"
}
run_customer blocked
# 仅明确合成未结夹具换成已终止的场景，旧原来源不做补写。
sale_mysql_root bk_customer -e "UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=99102"
if [[ "$joint" == 1 ]]; then
    # 同一 MySQL，两个域分别只有自己的 SELECT 账号。
    sale_mysql_root bk_listing < "$p/fixtures/listing-handoff-three-case-basis.sql"
    pass="$(openssl rand -hex 24)"
    sale_mysql_root bk_listing <<SQL
CREATE USER 'open_inventory_reader'@'127.0.0.1' IDENTIFIED BY '$pass';
GRANT SELECT ON bk_listing.* TO 'open_inventory_reader'@'127.0.0.1';
UPDATE listing_info SET owner_user_id=1 WHERE id IN (91101,91102,91103);
UPDATE listing_signing_draft SET actor_user_id=1 WHERE actor_user_id=123;
UPDATE listing_signing_registration SET actor_user_id=1,registered_company_id=100 WHERE actor_user_id=123;
UPDATE listing_transfer_submission SET actor_user_id=1 WHERE actor_user_id=123;
UPDATE listing_signing_draft_day_store_origin
 SET actor_user_id=1,company_id=100,attributed_store_org_id=101,attributed_store_business_id=501,
     attributed_mapping_version=1,attributed_membership_id=$membership,business_date='$day' WHERE actor_user_id=123;
UPDATE listing_signing_single_submission_day_store_origin
 SET actor_user_id=1,company_id=100,attributed_store_org_id=101,attributed_store_business_id=501,
     attributed_mapping_version=1,attributed_membership_id=$membership,business_date='$day' WHERE actor_user_id=123;
UPDATE listing_transfer_first_day_store_origin
 SET actor_user_id=1,company_id=100,attributed_store_org_id=101,attributed_store_business_id=501,
     attributed_mapping_version=1,attributed_membership_id=$membership,business_date='$day' WHERE actor_user_id=123;
SQL
fi
restart_sale_mysql
if [[ "$joint" == 1 ]]; then
    BK_OPEN_INVENTORY_DB_PASSWORD="$pass" BK_JOINT_ORIGIN_MEMBERSHIP="$membership" "$java_bin" -cp "$listingCp" \
        com.bkanent.listing.source.PackagedOpenMaterialsInventory "$mysql_port" BRIDGE &
    listing_reader_pid=$!
fi
run_customer prove
if [[ -n "$listing_reader_pid" ]]; then wait "$listing_reader_pid"; listing_reader_pid=; fi
[[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_day_store_origin')" == 1 ]]
[[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_command_receipt')" == 1 ]]
