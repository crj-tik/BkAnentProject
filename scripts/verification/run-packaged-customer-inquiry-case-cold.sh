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
ack="${BK_HANDOFF_CUSTOMER_RECEIPT:-0}"
enumerate="${BK_HANDOFF_CUSTOMER_OPEN_ENUM:-0}"
assets="${BK_HANDOFF_CUSTOMER_ASSET_ENUM:-0}"
if [[ "$assets" == 1 ]]; then [[ "$ack" == 0 && "$enumerate" == 0 && "$joint" == 0 ]]; fi
expected_origins=1
if [[ "$ack" == 1 ]]; then
    [[ ( "${BK_HANDOFF_CUSTOMER_ITEM:-0}" == 1 || "$enumerate" == 1 ) && "$joint" == 0 ]]
    probe_password="$(openssl rand -hex 32)"
    probe_marker="$(openssl rand -hex 32)"
    sale_mysql_root bk_marketing <<SQL
CREATE USER 'bk_handoff_material_probe'@'127.0.0.1' IDENTIFIED BY '$probe_password';
GRANT SELECT, INSERT, UPDATE ON bk_marketing.* TO 'bk_handoff_material_probe'@'127.0.0.1';
CREATE TABLE bk_handoff_material_probe_marker(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_handoff_material_probe_marker VALUES ('$probe_marker');
SQL
    printf '%s %s %s\n' "$mysql_port" "$probe_password" "$probe_marker" >"$bridge/.marketing-probe-db"
    mv "$bridge/.marketing-probe-db" "$bridge/marketing-probe-db"
fi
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
if [[ "$ack" == 1 ]]; then
    # 等 Marketing 原生案卷就绪后才开始 Auth 短时握手，编译不占用票据有效期。
    for _ in $(seq 1 1500); do
        [[ ! -f "$bridge/marketing-case-public" ]] || break
        sleep .1
    done
    [[ -f "$bridge/marketing-case-public" ]]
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
if [[ "$enumerate" == 1 ]]; then
    expected_origins=3
    sale_mysql_root bk_customer <<SQL
START TRANSACTION;
INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,status,validation_state,checked_listing_version,deleted)
VALUES (99104,90001,92004,41,1,'FOLLOWING','CONFIRMED','9',0),(99105,90002,92005,41,1,'OPEN','CONFIRMED','3',0);
INSERT INTO customer_inquiry_command_receipt(actor_user_id,operation,request_id,request_hash,inquiry_id,status) VALUES
(1,'customer.inquiry.create','following-enum-fixture',UNHEX(REPEAT('22',32)),99104,'COMPLETED'),
(1,'customer.inquiry.create','other-store-enum-fixture',UNHEX(REPEAT('33',32)),99105,'COMPLETED');
INSERT INTO customer_inquiry_day_store_origin
  (inquiry_id,listing_id,listing_version,command_digest,business_date,company_id,actor_user_id,broker_id,
   attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
   current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,
   command_id,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
VALUES (99104,92004,'9',REPEAT('22',32),'$day',100,1,41,$membership,101,501,1,72,102,502,1,
 'following-enum-fixture',REPEAT('22',32),REPEAT('33',32),REPEAT('44',32),5),
(99105,92005,'3',REPEAT('33',32),'$day',100,1,41,72,102,502,1,72,102,502,1,
 'other-store-enum-fixture',REPEAT('22',32),REPEAT('33',32),REPEAT('44',32),5);
COMMIT;
SQL
fi
if [[ "$assets" == 1 ]]; then
    expected_origins=2
    sale_mysql_root bk_customer <<SQL
START TRANSACTION;
SET @old_hash=SHA2('{"customerId":90001,"inquiryChannel":null,"inquiryContent":null,"listingId":92001}',256);
SET @new_hash=SHA2('{"customerId":90002,"inquiryChannel":null,"inquiryContent":null,"listingId":92005}',256);
INSERT INTO customer_profile_original_store(profile_id,profile_type,company_id,store_org_id,initial_owner_user_id,
    initial_broker_id,initial_identity_revision,created_ms,ingress_binding_sha256,signed_scope_sha256) VALUES
(90001,'CUSTOMER',100,101,1,41,0,1700000000000,REPEAT('a',64),REPEAT('b',64)),
(90002,'CUSTOMER',100,102,1,41,0,1700000000000,REPEAT('c',64),REPEAT('d',64));
UPDATE customer_inquiry_command_receipt SET request_hash=UNHEX(@old_hash) WHERE inquiry_id=99101;
UPDATE customer_inquiry_day_store_origin SET command_digest=@old_hash,verified_at_epoch=1700000100 WHERE inquiry_id=99101;
INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,status,validation_state,checked_listing_version,deleted)
VALUES (99105,90002,92005,41,1,'OPEN','CONFIRMED','3',0);
INSERT INTO customer_inquiry_command_receipt(actor_user_id,operation,request_id,request_hash,inquiry_id,status)
VALUES (1,'customer.inquiry.create','asset-other-store',UNHEX(@new_hash),99105,'COMPLETED');
INSERT INTO customer_inquiry_day_store_origin
  (inquiry_id,listing_id,listing_version,command_digest,business_date,company_id,actor_user_id,broker_id,
   attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
   current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,
   command_id,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
VALUES (99105,92005,'3',@new_hash,'$day',100,1,41,$membership,101,501,1,72,102,502,1,
 'asset-other-store',REPEAT('22',32),REPEAT('33',32),REPEAT('44',32),1700000100);
COMMIT;
SQL
fi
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
if [[ "$assets" == 1 ]]; then
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_day_store_origin WHERE attributed_store_org_id=101 AND current_store_org_id=102')" == 2 ]]
    run_customer prove & listing_reader_pid=$!
    for _ in $(seq 1 800); do
        [[ ! -f "$bridge/customer-assets-proof.json" ]] || break
        kill -0 "$listing_reader_pid" 2>/dev/null || { wait "$listing_reader_pid"; exit 1; }; sleep .05
    done
    [[ -f "$bridge/customer-assets-proof.json" ]]
    # 只破坏合成档案夹具的来源；保持问询、回执及原归因数据不变。
    sale_mysql_root bk_customer -e 'DELETE FROM customer_profile_original_store WHERE profile_id=90002'
    printf '%s\n' done >"$bridge/.customer-assets-source-missing"
    mv "$bridge/.customer-assets-source-missing" "$bridge/customer-assets-source-missing"
    wait "$listing_reader_pid"; listing_reader_pid=
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile_original_store')" == 1 ]]
    echo HANDOFF_NATIVE_CUSTOMER_ORIGINAL_ASSET_COLD_READ_ONLY_OK
elif [[ "$enumerate" == 1 ]]; then
    run_customer prove & listing_reader_pid=$!
    for _ in $(seq 1 700); do
        [[ ! -f "$bridge/customer-open-candidate-close" ]] || break
        kill -0 "$listing_reader_pid" 2>/dev/null || { wait "$listing_reader_pid"; exit 1; }; sleep .05
    done
    [[ -f "$bridge/customer-open-candidate-close" ]]
    sale_mysql_root bk_customer -e "UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id IN (99101,99104)"
    printf '%s\n' done >"$bridge/customer-open-candidate-closed"
    for _ in $(seq 1 300); do
        [[ ! -f "$bridge/customer-open-legacy-ready" ]] || break
        kill -0 "$listing_reader_pid" 2>/dev/null || { wait "$listing_reader_pid"; exit 1; }; sleep .02
    done
    [[ -f "$bridge/customer-open-legacy-ready" ]]
    sale_mysql_root bk_customer -e "UPDATE customer_listing_inquiry SET status='OPEN' WHERE id=99102"
    printf '%s\n' done >"$bridge/customer-open-legacy-restored"
    wait "$listing_reader_pid"; listing_reader_pid=
    sale_mysql_root bk_customer -e "UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=99102;
        UPDATE customer_listing_inquiry SET status='OPEN' WHERE id=99101;
        UPDATE customer_listing_inquiry SET status='FOLLOWING' WHERE id=99104"
else
    run_customer prove
fi
if [[ -n "$listing_reader_pid" ]]; then wait "$listing_reader_pid"; listing_reader_pid=; fi
[[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_day_store_origin')" == "$expected_origins" ]]
[[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_command_receipt')" == "$expected_origins" ]]
if [[ "$ack" == 1 ]]; then
    for _ in $(seq 1 600); do
        [[ ! -f "$bridge/customer-supplement-receipt-complete" ]] || break
        sleep .1
    done
    [[ -f "$bridge/customer-supplement-receipt-complete" ]]
    sql='SELECT CONCAT_WS("|",receipt_ref,received_at,supplement_version,item_ref,item_version,command_digest)
        FROM marketing_handoff_customer_supplement_receipt'
    before="$(sale_mysql_root bk_marketing -e "$sql")"
    expected_receipts=1; if [[ "$enumerate" == 1 ]]; then expected_receipts=2; fi
    [[ "$before" =~ ^[a-f0-9-]{36}\| && "$(printf '%s\n' "$before" | wc -l)" == "$expected_receipts" ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_work_receipt')" == 0 ]]
    archive="$(sale_mysql_root bk_marketing -e 'SELECT CONCAT_WS("|",cut_version,item_hash,item_json) FROM marketing_handoff_joint_cut')"
    restart_sale_mysql
    [[ "$(sale_mysql_root bk_marketing -e "$sql")" == "$before" ]]
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT CONCAT_WS("|",cut_version,item_hash,item_json) FROM marketing_handoff_joint_cut')" == "$archive" ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_day_store_origin')" == "$expected_origins" ]]
    if [[ "$enumerate" == 1 ]]; then
        [[ "$(sale_mysql_root bk_customer -e "SELECT GROUP_CONCAT(status ORDER BY id SEPARATOR ',') FROM customer_listing_inquiry WHERE id IN (99101,99102,99104,99105)")" == OPEN,CLOSED,FOLLOWING,OPEN ]]
        echo HANDOFF_NATIVE_CUSTOMER_OPEN_ENUM_EXACT_DIFF_COLD_OK
    else
        echo HANDOFF_NATIVE_CUSTOMER_MARKETING_SUPPLEMENT_RECEIPT_SINGLE_COLD_OK
    fi
fi
