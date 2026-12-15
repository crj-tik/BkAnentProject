#!/usr/bin/env bash
# 真 MySQL 原账、同一只读事务跑三类，不启动应用、不触已交付环境。
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
p="$root/scripts/verification"
if ps -eo comm= | grep -qx mysqld; then echo '已有本地 MySQL，不再启动'; exit 5; fi
w="$(mktemp -d /tmp/bk-listing-handoff-three.XXXXXXXX)"
chmod 700 "$w"
logs="${BK_LISTING_HANDOFF_LOGDIR:-$w/logs}"
mkdir -p "$logs"
sale_mysql_pid=
cleanup() {
    if [[ -n "$sale_mysql_pid" ]]; then
        "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$mysql_port" -uroot shutdown >/dev/null 2>&1 || kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" || true
    fi
}
trap cleanup EXIT
native_listing=true; native_customer=false; native_auth=false; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
sale_mysql_root bk_listing <<'SQL'
SET @h=UNHEX(REPEAT('11',32)); SET @d=REPEAT('11',32); SET @r=UNHEX(REPEAT('22',32));
INSERT INTO listing_info(id,broker_id,title,address,layout,area,total_price,status,owner_user_id,owner_customer_id,version)
VALUES (91101,41,'fixture','fixture','fixture',90,1000,'ON_SALE',123,12,5),
       (91102,41,'fixture','fixture','fixture',90,1000,'ON_SALE',123,12,5),
       (91103,41,'fixture','fixture','fixture',90,1000,'ON_SALE',123,12,5);
INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,broker_id,request_id,created_ms)
VALUES ('draft-open',91101,5,11,12,123,41,'draft-open-cmd',1),
       ('draft-registered',91102,5,11,12,123,41,'draft-registered-cmd',1),
       ('draft-transfer',91103,5,11,12,123,41,'draft-transfer-cmd',1);
INSERT INTO listing_signing_draft_day_store_origin VALUES
       ('draft-open',91101,5,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'draft-open-cmd',@d,@d,@d,8),
       ('draft-registered',91102,5,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'draft-registered-cmd',@d,@d,@d,8);
INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision,registered_company_id)
VALUES ('sign-correct','draft-registered','hold-sign',123,'sign-command',@h,1,1000,'fixture','buyer',1,'seller',1,2,'CORRECTION_REQUIRED',2,101),
       ('sign-approved','draft-transfer','hold-transfer',123,'sign-approved-command',@h,1,1000,'fixture','buyer',1,'seller',1,2,'APPROVED',2,101);
INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms)
VALUES (91102,'hold-sign','sign-correct',2),(91103,'hold-transfer','sign-approved',2);
INSERT INTO listing_signing_revision(signing_id,revision_after,event_id,listing_id,hold_id,actor_user_id,action,request_id,request_hash,reason,recorded_ms)
VALUES ('sign-correct',2,'sign-return',91102,'hold-sign',124,'RETURN','sign-return-cmd',@r,'fixture',4);
INSERT INTO listing_signing_single_submission_day_store_origin VALUES
       ('sign-correct','draft-registered','hold-sign',91102,5,@d,@d,@d,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'sign-command',@d,@d,@d,8);
INSERT INTO listing_signing_approval VALUES
       ('approval',91103,'sign-approved','hold-transfer',124,'sign-approval-cmd',@r,1,2,1,5,@h,'fixture',4);
INSERT INTO listing_transfer_submission VALUES
       ('transfer-material',91103,'sign-approved','approval','hold-transfer',2,1,123,41,'transfer-submit-cmd',@r,@h,5,'fixture','fixture',6);
INSERT INTO listing_transfer_return VALUES
       ('transfer-return',91103,'sign-approved','transfer-material',1,125,'transfer-return-cmd',@r,'fixture',7);
INSERT INTO listing_transfer_first_day_store_origin VALUES
       ('transfer-material',91103,'sign-approved','approval','hold-transfer',2,1,@d,'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'transfer-submit-cmd',@d,@d,@d,8);
SQL
pass="$(openssl rand -hex 24)"
sale_mysql_root bk_listing <<SQL
CREATE USER 'open_inventory_reader'@'127.0.0.1' IDENTIFIED BY '$pass';
GRANT SELECT ON bk_listing.* TO 'open_inventory_reader'@'127.0.0.1';
SQL
mkdir "$w/boot" "$w/classes"
(cd "$w/boot"; "${JAVA_HOME:+$JAVA_HOME/bin/}jar" xf "$root/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar" BOOT-INF/lib)
cp="$w/classes:$root/listing-master-service/target/classes:$w/boot/BOOT-INF/lib/*"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$cp" -d "$w/classes" "$p/fixtures/PackagedOpenMaterialsInventory.java"
probe() {
    BK_OPEN_INVENTORY_DB_PASSWORD="$pass" "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$cp" \
        com.bkanent.listing.source.PackagedOpenMaterialsInventory "$mysql_port" "$1"
}
if [[ -n "${BK_HANDOFF_REAL_CASE_BRIDGE:-}" ]]; then
    day="$(TZ=Asia/Shanghai date +%F)"
    sale_mysql_root bk_listing <<SQL
UPDATE listing_info SET owner_user_id=1 WHERE id IN (91101,91102,91103);
UPDATE listing_signing_draft SET actor_user_id=1 WHERE actor_user_id=123;
UPDATE listing_signing_registration SET actor_user_id=1,registered_company_id=100 WHERE actor_user_id=123;
UPDATE listing_transfer_submission SET actor_user_id=1 WHERE actor_user_id=123;
UPDATE listing_signing_draft_day_store_origin
    SET actor_user_id=1,company_id=100,attributed_store_org_id=101,attributed_store_business_id=501,
        attributed_mapping_version=1,attributed_membership_id=1,business_date='$day' WHERE actor_user_id=123;
UPDATE listing_signing_single_submission_day_store_origin
    SET actor_user_id=1,company_id=100,attributed_store_org_id=101,attributed_store_business_id=501,
        attributed_mapping_version=1,attributed_membership_id=1,business_date='$day' WHERE actor_user_id=123;
UPDATE listing_transfer_first_day_store_origin
    SET actor_user_id=1,company_id=100,attributed_store_org_id=101,attributed_store_business_id=501,
        attributed_mapping_version=1,attributed_membership_id=1,business_date='$day' WHERE actor_user_id=123;
SQL
    probe BRIDGE
    exit 0
fi
sale_mysql_root bk_listing < "$p/fixtures/listing-handoff-pending-signing.sql"
sale_mysql_root bk_listing < "$p/fixtures/listing-handoff-formal-appointment.sql"
probe WARM
sale_mysql_root bk_listing -e "UPDATE listing_viewing_appointment SET status='SCHEDULED' WHERE appointment_id='handoff-appt-cancel'"
probe BLOCKED
sale_mysql_root bk_listing -e "UPDATE listing_viewing_appointment SET status='CANCELLED' WHERE appointment_id='handoff-appt-cancel'"
sale_mysql_root bk_listing -e "UPDATE listing_viewing_appointment SET planned_ms=(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))+3600)*1000 WHERE appointment_id='handoff-appt-expired'"
probe BLOCKED
sale_mysql_root bk_listing -e "UPDATE listing_viewing_appointment SET planned_ms=109000 WHERE appointment_id='handoff-appt-expired'"
sale_mysql_root bk_listing -e "UPDATE listing_viewing_appointment_day_store_origin SET command_digest=REPEAT('22',32) WHERE appointment_id='handoff-appt-next'"
probe BLOCKED
sale_mysql_root bk_listing -e "UPDATE listing_viewing_appointment_day_store_origin SET command_digest=REPEAT('44',32) WHERE appointment_id='handoff-appt-next'"
sale_mysql_root bk_listing -e "UPDATE listing_signing_collaboration_correction_confirm SET snapshot_hash=REPEAT('55',32) WHERE proposal_id='proposal-dr' AND side='BUYER'"
probe BLOCKED
sale_mysql_root bk_listing -e "UPDATE listing_signing_collaboration_correction_confirm SET snapshot_hash=REPEAT('44',32) WHERE proposal_id='proposal-dr' AND side='BUYER'"
sale_mysql_root bk_listing -e "UPDATE listing_info SET version=6 WHERE id=91104"
probe BLOCKED
sale_mysql_root bk_listing -e "UPDATE listing_info SET version=5 WHERE id=91104"
sale_mysql_root bk_listing -e "UPDATE listing_signing_registration SET registration_revision=4 WHERE signing_id='pending-sr'"
probe BLOCKED
sale_mysql_root bk_listing -e "UPDATE listing_signing_registration SET registration_revision=3 WHERE signing_id='pending-sr'"
sale_mysql_root bk_listing -e "UPDATE listing_info SET version=6 WHERE id=91102"
probe BLOCKED
sale_mysql_root bk_listing -e "UPDATE listing_info SET version=5 WHERE id=91102"
sale_mysql_root bk_listing -e "DELETE FROM listing_signing_single_submission_day_store_origin WHERE signing_id='sign-correct'"
probe BLOCKED
sale_mysql_root bk_listing -e "INSERT INTO listing_signing_single_submission_day_store_origin VALUES ('sign-correct','draft-registered','hold-sign',91102,5,REPEAT('11',32),REPEAT('11',32),REPEAT('11',32),'2026-12-15',101,123,41,71,881,1881,9,72,882,1882,4,'sign-command',REPEAT('11',32),REPEAT('11',32),REPEAT('11',32),8)"
restart_sale_mysql
probe COLD
[[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_completion')" == 0 ]]
echo 'HANDOFF_LISTING_SIGNED_NATIVE_WITH_FORMAL_APPOINTMENT_PARTIAL_ONLY'
