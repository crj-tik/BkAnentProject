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
reader=
cleanup() {
    if [[ -n "$reader" ]]; then kill "$reader" 2>/dev/null || true; wait "$reader" || true; fi
    if [[ -n "$sale_mysql_pid" ]]; then
        "${mysql_env[@]}" MYSQL_PWD="$mysql_root_pw" "$mysql_base/bin/mysqladmin" --no-defaults --protocol=TCP --host=127.0.0.1 --port="$mysql_port" -uroot shutdown >/dev/null 2>&1 || kill "$sale_mysql_pid" 2>/dev/null || true
        wait "$sale_mysql_pid" || true
    fi
}
trap cleanup EXIT
native_listing=true; native_customer=false; native_auth=false; native_internal=false
source "$p/packaged-sale-native-mysql.sh"
start_sale_mysql
sale_mysql_root bk_listing < "$p/fixtures/listing-handoff-three-case-basis.sql"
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
    if [[ "${BK_HANDOFF_LISTING_ADDITIONAL:-0}" == 1 || "${BK_HANDOFF_LISTING_FIVE:-0}" == 1 ]]; then
        sale_mysql_root bk_listing < "$p/fixtures/listing-handoff-pending-signing.sql"
        sale_mysql_root bk_listing < "$p/fixtures/listing-handoff-formal-appointment.sql"
        sale_mysql_root bk_listing <<SQL
UPDATE listing_info SET owner_user_id=1 WHERE id=91104;
UPDATE listing_signing_draft SET actor_user_id=1 WHERE draft_id='draft-si';
UPDATE listing_signing_registration SET actor_user_id=1,registered_company_id=100 WHERE signing_id='pending-si';
UPDATE listing_signing_single_submission_day_store_origin
 SET actor_user_id=1,company_id=100,attributed_store_org_id=101,attributed_store_business_id=501,
     attributed_mapping_version=1,attributed_membership_id=1,business_date='$day' WHERE signing_id='pending-si';
UPDATE listing_viewing_appointment SET actor_user_id=1;
UPDATE listing_viewing_appointment_cancellation SET actor_user_id=1;
UPDATE listing_viewing_appointment_day_store_origin
 SET actor_user_id=1,company_id=100,attributed_store_org_id=101,attributed_store_business_id=501,
     attributed_mapping_version=1,attributed_membership_id=1,business_date='$day';
CREATE TABLE isolated_formal_origin AS SELECT * FROM listing_viewing_appointment_day_store_origin
 WHERE appointment_id='handoff-appt-next';
CREATE TABLE isolated_pending_origin AS SELECT * FROM listing_signing_single_submission_day_store_origin
 WHERE signing_id='pending-si';
DELETE FROM listing_viewing_appointment_day_store_origin WHERE appointment_id='handoff-appt-next';
SQL
        before="$(sale_mysql_root bk_listing -e "SELECT planned_ms FROM listing_viewing_appointment WHERE appointment_id='handoff-appt-next'")"
        [[ "$before" =~ ^[0-9]+$ ]]
        printf '%s\n' "$before" >"$BK_HANDOFF_REAL_CASE_BRIDGE/listing-additional-fixture-planned"
        if [[ "${BK_HANDOFF_LISTING_FIVE:-0}" == 1 ]]; then
            sale_mysql_root bk_listing <<SQL
CREATE TABLE isolated_return_sign AS SELECT * FROM listing_signing_single_submission_day_store_origin WHERE signing_id='sign-correct';
CREATE TABLE isolated_return_transfer AS SELECT * FROM listing_transfer_first_day_store_origin WHERE submission_id='transfer-material';
CREATE TABLE isolated_open_draft AS SELECT * FROM listing_signing_draft_day_store_origin WHERE draft_id='draft-open';
SQL
        fi
        if [[ "${BK_HANDOFF_LISTING_PENDING_TRANSFER_BOARD:-0}" == 1 ]]; then
            # 受管原生合成库新增同案另一笔现待审材料；既有退回仍原样。
            sale_mysql_root bk_listing <<SQL
SET @h=UNHEX(REPEAT('11',32)); SET @d=REPEAT('11',32); SET @r=UNHEX(REPEAT('22',32));
INSERT INTO listing_info(id,broker_id,title,address,layout,area,total_price,status,owner_user_id,owner_customer_id,version)
VALUES (91975,41,'fixture','fixture','fixture',90,1000,'ON_SALE',1,12,5);
INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,broker_id,request_id,created_ms)
VALUES ('draft-transfer-review',91975,5,11,12,1,41,'draft-transfer-review-cmd',1);
INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision,registered_company_id)
VALUES ('sign-transfer-review','draft-transfer-review','hold-transfer-review',1,'sign-transfer-review-cmd',@h,1,1000,'fixture','buyer',1,'seller',1,2,'APPROVED',2,100);
INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms)
VALUES (91975,'hold-transfer-review','sign-transfer-review',2);
INSERT INTO listing_signing_approval VALUES
('approval-transfer-review',91975,'sign-transfer-review','hold-transfer-review',124,'sign-approval-review-cmd',@r,1,2,1,5,@h,'fixture',4);
INSERT INTO listing_transfer_submission VALUES
('material-transfer-review',91975,'sign-transfer-review','approval-transfer-review','hold-transfer-review',2,1,1,41,'transfer-material-review-cmd',@r,@h,5,'fixture','fixture',6);
INSERT INTO listing_transfer_first_day_store_origin VALUES
('material-transfer-review',91975,'sign-transfer-review','approval-transfer-review','hold-transfer-review',
2,1,@d,'$day',100,1,41,1,101,501,1,72,882,1882,4,'transfer-material-review-cmd',@d,@d,@d,8);
SQL
        fi
        if [[ "${BK_HANDOFF_LISTING_PENDING_ITEM:-0}" == 1 ]]; then
            [[ "${BK_HANDOFF_LISTING_FIVE:-0}" == 1 ]]
            sale_mysql_root bk_listing -e 'INSERT INTO listing_viewing_appointment_day_store_origin SELECT * FROM isolated_formal_origin'
            typed_receipt="${BK_HANDOFF_LISTING_PENDING_RECEIPT:-0}"
            if [[ "$typed_receipt" == 1 ]]; then
                # 写账号只存在于同一回环数据库的 Marketing 测试 schema，Listing 仍只有 SELECT。
                probe_password="$(openssl rand -hex 32)"
                probe_marker="$(openssl rand -hex 32)"
                sale_mysql_root bk_marketing <<SQL
CREATE USER 'bk_handoff_material_probe'@'127.0.0.1' IDENTIFIED BY '$probe_password';
GRANT SELECT, INSERT, UPDATE ON bk_marketing.* TO 'bk_handoff_material_probe'@'127.0.0.1';
CREATE TABLE bk_handoff_material_probe_marker(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_handoff_material_probe_marker VALUES ('$probe_marker');
SQL
            fi
            restart_sale_mysql
            if [[ "$typed_receipt" == 1 ]]; then
                (
                    umask 077
                    printf '%s %s %s\n' "$mysql_port" "$probe_password" "$probe_marker" >"$BK_HANDOFF_REAL_CASE_BRIDGE/.marketing-probe-db"
                    mv "$BK_HANDOFF_REAL_CASE_BRIDGE/.marketing-probe-db" "$BK_HANDOFF_REAL_CASE_BRIDGE/marketing-probe-db"
                )
                for _ in $(seq 1 1200); do
                    [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/marketing-case-public" ]] || break
                    sleep .1
                done
                [[ -f "$BK_HANDOFF_REAL_CASE_BRIDGE/marketing-case-public" ]]
            fi
            probe BRIDGE
            if [[ "$typed_receipt" == 1 ]]; then
                for _ in $(seq 1 500); do
                    [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/listing-pending-receipt-complete" ]] || break
                    sleep .1
                done
                [[ -f "$BK_HANDOFF_REAL_CASE_BRIDGE/listing-pending-receipt-complete" ]]
                sql='SELECT CONCAT_WS("|",receipt_ref,received_at,supplement_version,item_ref,item_version,command_digest,item_kind)
                     FROM marketing_handoff_listing_supplement_receipt'
                stored="$(sale_mysql_root bk_marketing -e "$sql")"
                [[ "$stored" =~ ^[a-f0-9-]{36}\| && "$stored" =~ LISTING_PENDING_SIGNING$ ]]
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_listing_supplement_receipt')" == 1 ]]
                cut="$(sale_mysql_root bk_marketing -e 'SELECT item_hash FROM marketing_handoff_joint_cut')"
                [[ "$cut" =~ ^[a-f0-9]{64}$ ]]
                restart_sale_mysql
                [[ "$(sale_mysql_root bk_marketing -e "$sql")" == "$stored" ]]
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT item_hash FROM marketing_handoff_joint_cut')" == "$cut" ]]
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_customer_supplement_receipt')" == 0 ]]
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_work_receipt')" == 0 ]]
                echo 'HANDOFF_LISTING_PENDING_NATIVE_SOURCE_TO_REAL_RECEIPT_ONE_COLD_OK'
            fi
            [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_approval')" == 1 ]]
            [[ "$(sale_mysql_root bk_listing -e "SELECT status FROM listing_signing_registration WHERE signing_id='pending-si'")" == PENDING_REVIEW ]]
            echo 'HANDOFF_LISTING_NATIVE_PENDING_SIGNING_OPAQUE_SOURCE_NO_ACTION_OK'
            exit 0
        fi
        if [[ "${BK_HANDOFF_LISTING_DRAFT_ITEMS:-0}" == 1 ]]; then
            # 签名定向草稿与全量缺证压力用例分开，不重用一张 5 秒真实短票跑两轮。
            sale_mysql_root bk_listing -e "INSERT INTO listing_viewing_appointment_day_store_origin SELECT * FROM isolated_formal_origin"
            local_sql="SELECT CONCAT_WS('|',d.draft_id,d.listing_version,o.receipt_digest,o.operation_digest,o.ingress_body_hash)
                FROM listing_signing_draft d JOIN listing_signing_draft_day_store_origin o ON o.draft_id=d.draft_id
                WHERE d.draft_id='draft-open' AND NOT EXISTS(SELECT 1 FROM listing_signing_registration r WHERE r.draft_id=d.draft_id)"
            returned_sql="SELECT CONCAT_WS('|',r.signing_id,r.initial_hold_id,r.status,r.registration_revision,q.event_id,HEX(q.request_hash))
                FROM listing_signing_registration r JOIN listing_signing_revision q
                  ON q.signing_id=r.signing_id AND q.revision_after=r.registration_revision AND q.action='RETURN'
                WHERE r.signing_id='sign-correct'"
            expected_return="$(sale_mysql_root bk_listing -e "$returned_sql")"
            [[ "$expected_return" == sign-correct\|*\|CORRECTION_REQUIRED\|2\|sign-return\|* ]]
            returned_transfer_sql="SELECT CONCAT_WS('|',r.return_id,s.submission_id,s.approval_id,s.hold_id,s.evidence_revision,
                            HEX(s.content_digest),HEX(r.request_hash))
                       FROM listing_transfer_return r JOIN listing_transfer_submission s ON s.submission_id=r.submission_id
                       WHERE r.return_id='transfer-return'"
            expected_transfer="$(sale_mysql_root bk_listing -e "$returned_transfer_sql")"
            [[ "$expected_transfer" == transfer-return\|transfer-material\|* ]]
            transfer_count="$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_completion')"
            expected_draft="$(sale_mysql_root bk_listing -e "$local_sql")"
            [[ "$expected_draft" == draft-open\|5\|* ]]
            approvals="$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_approval')"
            draft_ack="${BK_HANDOFF_LISTING_DRAFT_RECEIPT:-0}"
            if [[ "${BK_HANDOFF_PENDING_TRANSFER_REAL_ACK:-0}" == 1 ]]; then draft_ack=1; fi
            if [[ "$draft_ack" == 1 ]]; then
                probe_password="$(openssl rand -hex 32)"
                probe_marker="$(openssl rand -hex 32)"
                sale_mysql_root bk_marketing <<SQL
CREATE USER 'bk_handoff_material_probe'@'127.0.0.1' IDENTIFIED BY '$probe_password';
GRANT SELECT, INSERT, UPDATE ON bk_marketing.* TO 'bk_handoff_material_probe'@'127.0.0.1';
CREATE TABLE bk_handoff_material_probe_marker(nonce CHAR(64) PRIMARY KEY);
INSERT INTO bk_handoff_material_probe_marker VALUES ('$probe_marker');
SQL
            fi
            restart_sale_mysql
            if [[ "$draft_ack" == 1 ]]; then
                printf '%s %s %s\n' "$mysql_port" "$probe_password" "$probe_marker" >"$BK_HANDOFF_REAL_CASE_BRIDGE/.marketing-probe-db"
                mv "$BK_HANDOFF_REAL_CASE_BRIDGE/.marketing-probe-db" "$BK_HANDOFF_REAL_CASE_BRIDGE/marketing-probe-db"
            fi
            if [[ "${BK_HANDOFF_LISTING_FIVE_ITEMS:-0}" == 1 && "${BK_HANDOFF_LISTING_FIVE_UNIFIED_ONLY:-0}" != 1 ]]; then
                probe BRIDGE & reader=$!
                for _ in $(seq 1 900); do
                    [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/five-fixture-drift-ready" ]] || break
                    kill -0 "$reader" 2>/dev/null || { wait "$reader"; exit 1; }; sleep .1
                done
                [[ -f "$BK_HANDOFF_REAL_CASE_BRIDGE/five-fixture-drift-ready" ]]
                sale_mysql_root bk_listing -e "START TRANSACTION;
                    UPDATE listing_viewing_appointment SET planned_ms=planned_ms+10000 WHERE appointment_id='handoff-appt-next';
                    UPDATE listing_viewing_appointment_day_store_origin SET planned_ms=planned_ms+10000 WHERE appointment_id='handoff-appt-next';
                    COMMIT"
                printf '%s\n' changed >"$BK_HANDOFF_REAL_CASE_BRIDGE/five-fixture-drift-mutated"
                for _ in $(seq 1 500); do
                    [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/five-fixture-zero-ready" ]] || break
                    kill -0 "$reader" 2>/dev/null || { wait "$reader"; exit 1; }; sleep .02
                done
                [[ -f "$BK_HANDOFF_REAL_CASE_BRIDGE/five-fixture-zero-ready" ]]
                sale_mysql_root bk_listing -e "CREATE TABLE isolated_five_open_draft AS SELECT * FROM listing_signing_draft WHERE draft_id='draft-open';
                    START TRANSACTION;
                    DELETE FROM listing_signing_draft_day_store_origin WHERE draft_id='draft-open';
                    DELETE FROM listing_signing_draft WHERE draft_id='draft-open';
                    UPDATE listing_viewing_appointment SET planned_ms=$before WHERE appointment_id='handoff-appt-next';
                    UPDATE listing_viewing_appointment_day_store_origin SET planned_ms=$before WHERE appointment_id='handoff-appt-next';
                    COMMIT"
                printf '%s\n' changed >"$BK_HANDOFF_REAL_CASE_BRIDGE/five-fixture-zero-mutated"
                for _ in $(seq 1 500); do
                    [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/five-fixture-cross-store-ready" ]] || break
                    kill -0 "$reader" 2>/dev/null || { wait "$reader"; exit 1; }; sleep .02
                done
                [[ -f "$BK_HANDOFF_REAL_CASE_BRIDGE/five-fixture-cross-store-ready" ]]
                sale_mysql_root bk_listing -e "UPDATE listing_viewing_appointment_day_store_origin SET attributed_store_business_id=502
                    WHERE appointment_id='handoff-appt-next'"
                printf '%s\n' changed >"$BK_HANDOFF_REAL_CASE_BRIDGE/five-fixture-cross-store-mutated"
                wait "$reader"; reader=
                sale_mysql_root bk_listing -e "START TRANSACTION;
                    UPDATE listing_viewing_appointment_day_store_origin SET attributed_store_business_id=501 WHERE appointment_id='handoff-appt-next';
                    INSERT INTO listing_signing_draft SELECT * FROM isolated_five_open_draft;
                    INSERT INTO listing_signing_draft_day_store_origin SELECT * FROM isolated_open_draft;
                    COMMIT"
            elif [[ "${BK_HANDOFF_PENDING_TRANSFER_ACK_DRIFT:-0}" == 1 ]]; then
                [[ "${BK_HANDOFF_PENDING_TRANSFER_REAL_ACK:-0}" == 1 ]]
                probe BRIDGE & reader=$!
                for _ in $(seq 1 1600); do
                    [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/pending-transfer-ack-drift-ready" ]] || break
                    kill -0 "$reader" 2>/dev/null || { wait "$reader"; exit 1; }; sleep .025
                done
                [[ -f "$BK_HANDOFF_REAL_CASE_BRIDGE/pending-transfer-ack-drift-ready" ]]
                sale_mysql_root bk_listing -e "UPDATE listing_transfer_first_day_store_origin
                     SET material_digest=REPEAT('a',64) WHERE submission_id='material-transfer-review'"
                printf '%s\n' changed >"$BK_HANDOFF_REAL_CASE_BRIDGE/pending-transfer-ack-drift-mutated"
                wait "$reader"; reader=
                sale_mysql_root bk_listing -e "UPDATE listing_transfer_first_day_store_origin
                     SET material_digest=REPEAT('1',64) WHERE submission_id='material-transfer-review'"
                [[ "$(cat "$BK_HANDOFF_REAL_CASE_BRIDGE/pending-transfer-ack-drift-denied")" == AUTHORIZATION_UNAVAILABLE ]]
                echo 'HANDOFF_LISTING_PENDING_TRANSFER_NATIVE_MATERIAL_DRIFT_DENIED'
            else
                probe BRIDGE
            fi
            [[ "$(sale_mysql_root bk_listing -e "$returned_transfer_sql")" == "$expected_transfer" ]]
            [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_completion')" == "$transfer_count" ]]
            [[ "$(sale_mysql_root bk_listing -e "$returned_sql")" == "$expected_return" ]]
            [[ "$(sale_mysql_root bk_listing -e "$local_sql")" == "$expected_draft" ]]
            [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_approval')" == "$approvals" ]]
            if [[ "${BK_HANDOFF_PENDING_TRANSFER_REAL_ACK:-0}" == 1 ]]; then
                for _ in $(seq 1 400); do
                    [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/pending-transfer-native-ack-complete" ]] || break
                    sleep .05
                done
                [[ -f "$BK_HANDOFF_REAL_CASE_BRIDGE/pending-transfer-native-ack-complete" ]]
                receipt_sql="SELECT CONCAT_WS('|',receipt_ref,receiver_id,item_kind,item_ref,item_version,request_key,received_at)
                     FROM marketing_handoff_listing_supplement_receipt"
                stored="$(sale_mysql_root bk_marketing -e "$receipt_sql")"
                [[ "$stored" =~ ^[a-f0-9-]{36}\|6\|LISTING_PENDING_TRANSFER\|[a-f0-9]{64}\|[a-f0-9]{64}\|real-pending-transfer-receipt\| ]]
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_listing_supplement_receipt')" == 1 ]]
                archive="$(sale_mysql_root bk_marketing -e 'SELECT item_hash FROM marketing_handoff_joint_cut')"
                original="SELECT LOWER(HEX(s.content_digest)) FROM listing_transfer_submission s
                    JOIN listing_transfer_first_day_store_origin o ON o.submission_id=s.submission_id
                    AND o.material_digest=LOWER(HEX(s.content_digest))
                    WHERE s.submission_id='material-transfer-review'
                      AND NOT EXISTS (SELECT 1 FROM listing_transfer_return r WHERE r.submission_id=s.submission_id)"
                digest="$(sale_mysql_root bk_listing -e "$original")"
                [[ "$digest" =~ ^[a-f0-9]{64}$ ]]
                restart_sale_mysql
                [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$stored" ]]
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT item_hash FROM marketing_handoff_joint_cut')" == "$archive" ]]
                [[ "$(sale_mysql_root bk_listing -e "$original")" == "$digest" ]]
                [[ "$(sale_mysql_root bk_listing -e "$returned_transfer_sql")" == "$expected_transfer" ]]
                [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_completion')" == 0 ]]
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_work_receipt')" == 0 ]]
                echo 'HANDOFF_LISTING_PENDING_TRANSFER_TRUE_SOURCE_TO_2560_ACK_COLD_OK'
                exit 0
            fi
            if [[ "$draft_ack" == 1 ]]; then
                for _ in $(seq 1 500); do
                    [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/draft-receipt-complete" ]] || break
                    sleep .1
                done
                [[ -f "$BK_HANDOFF_REAL_CASE_BRIDGE/draft-receipt-complete" ]]
                receipt_sql='SELECT CONCAT_WS("|",receipt_ref,receiver_id,item_kind,item_ref,item_version) FROM marketing_handoff_listing_supplement_receipt'
                receipt="$(sale_mysql_root bk_marketing -e "$receipt_sql")"
                if [[ "${BK_HANDOFF_LISTING_FIVE_ITEMS:-0}" == 1 ]]; then
                    [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_listing_supplement_receipt')" == 3 ]]
                    restart_sale_mysql
                    [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$receipt" ]]
                    [[ "$(sale_mysql_root bk_listing -e "$local_sql")" == "$expected_draft" ]]
                    [[ "$(sale_mysql_root bk_listing -e "$returned_sql")" == "$expected_return" ]]
                    [[ "$(sale_mysql_root bk_listing -e "$returned_transfer_sql")" == "$expected_transfer" ]]
                    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 3 ]]
                    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_completion')" == "$transfer_count" ]]
                    [[ "$(sale_mysql_root bk_listing -e "SELECT planned_ms FROM listing_viewing_appointment WHERE appointment_id='handoff-appt-next'")" == "$before" ]]
                    echo 'HANDOFF_LISTING_FIVE_EXACT_DIFF_SOURCE_AND_LEDGER_COLD_OK'
                    exit 0
                fi
                kind=LISTING_UNSUBMITTED_SIGNING_DRAFT
                if [[ "${BK_HANDOFF_LISTING_RETURNED_SIGN_ITEMS:-0}" == 1 ]]; then kind=LISTING_RETURNED_SIGNING; fi
                if [[ "${BK_HANDOFF_LISTING_RETURNED_TRANSFER_ITEMS:-0}" == 1 ]]; then kind=LISTING_RETURNED_TRANSFER; fi
                if [[ "${BK_HANDOFF_LISTING_FORMAL_APPOINTMENT_ITEMS:-0}" == 1 ]]; then kind=LISTING_FUTURE_FORMAL_APPOINTMENT; fi
                [[ "$receipt" =~ ^[a-f0-9-]{36}\|6\|$kind\|[a-f0-9]{64}\|[a-f0-9]{64}$ ]]
                restart_sale_mysql
                [[ "$(sale_mysql_root bk_marketing -e "$receipt_sql")" == "$receipt" ]]
                [[ "$(sale_mysql_root bk_listing -e "$local_sql")" == "$expected_draft" ]]
                [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_approval')" == "$approvals" ]]
                [[ "$(sale_mysql_root bk_listing -e "$returned_sql")" == "$expected_return" ]]
                if [[ "$kind" == LISTING_RETURNED_TRANSFER ]]; then
                    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_completion')" == "$transfer_count" ]]
                    echo 'HANDOFF_LISTING_RETURNED_TRANSFER_SINGLE_TYPED_RECEIPT_COLD_OK'
                elif [[ "$kind" == LISTING_FUTURE_FORMAL_APPOINTMENT ]]; then
                    [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_transfer_completion')" == "$transfer_count" ]]
                    echo 'HANDOFF_LISTING_FORMAL_APPOINTMENT_SINGLE_TYPED_RECEIPT_COLD_OK'
                elif [[ "$kind" == LISTING_RETURNED_SIGNING ]]; then
                    echo 'HANDOFF_LISTING_RETURNED_SIGNING_SINGLE_TYPED_RECEIPT_COLD_OK'
                else
                    echo 'HANDOFF_LISTING_UNSUBMITTED_DRAFT_SINGLE_2450_RECEIPT_COLD_OK'
                fi
            else
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_listing_supplement_receipt')" == 0 ]]
            fi
            if [[ "${BK_HANDOFF_LISTING_FORMAL_APPOINTMENT_ITEMS:-0}" == 1 ]]; then
                appointment_sql="SELECT CONCAT_WS('|',a.appointment_id,a.status,a.planned_ms,a.listing_version,
                                    HEX(a.request_hash),o.command_digest,o.business_date,o.attributed_mapping_version)
                    FROM listing_viewing_appointment a JOIN listing_viewing_appointment_day_store_origin o ON o.appointment_id=a.appointment_id
                    WHERE a.appointment_id='handoff-appt-next' AND a.planned_ms=o.planned_ms AND a.listing_version=o.listing_version"
                appointment="$(sale_mysql_root bk_listing -e "$appointment_sql")"
                [[ "$appointment" == handoff-appt-next\|SCHEDULED\|* ]]
                restart_sale_mysql
                [[ "$(sale_mysql_root bk_listing -e "$appointment_sql")" == "$appointment" ]]
                [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 3 ]]
                [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_listing_supplement_receipt')" == "$draft_ack" ]]
                echo 'HANDOFF_LISTING_FORMAL_APPOINTMENT_ORIGINAL_AND_SCOPE_COLD_OK'
            fi
            echo 'HANDOFF_LISTING_UNSUBMITTED_2330_NATIVE_AFTER_COLD_OK'
            exit 0
        fi
        restart_sale_mysql
        probe BRIDGE &
        reader=$!
        await_phase() {
            for _ in $(seq 1 1600); do
                [[ ! -f "$BK_HANDOFF_REAL_CASE_BRIDGE/listing-additional-blocked-$1" ]] || return 0
                kill -0 "$reader" 2>/dev/null || break
                sleep .025
            done
            return 1
        }
        phases=(formal pending)
        if [[ "${BK_HANDOFF_LISTING_FIVE:-0}" == 1 ]]; then phases+=(returned-signing returned-transfer draft cross-store drift); fi
        for phase in "${phases[@]}"; do
            if [[ "$phase" == drift ]]; then
                # 首份快照后改合成预约；两次各有合法来源但不是同截点。
                await_phase drift-begin || { wait "$reader" || true; exit 1; }
                sale_mysql_root bk_listing -e "START TRANSACTION; UPDATE listing_viewing_appointment SET planned_ms=$before+60000
                    WHERE appointment_id='handoff-appt-next'; UPDATE listing_viewing_appointment_day_store_origin SET planned_ms=$before+60000
                    WHERE appointment_id='handoff-appt-next'; COMMIT"
                printf '%s\n' ready >"$BK_HANDOFF_REAL_CASE_BRIDGE/listing-additional-restored-drift-begin"
            fi
            await_phase "$phase" || { wait "$reader" || true; exit 1; }
            case "$phase" in
                formal) sql="INSERT INTO listing_viewing_appointment_day_store_origin SELECT * FROM isolated_formal_origin;
                        DELETE FROM listing_signing_single_submission_day_store_origin WHERE signing_id='pending-si'" ;;
                pending) sql="INSERT INTO listing_signing_single_submission_day_store_origin SELECT * FROM isolated_pending_origin"
                    if [[ "${BK_HANDOFF_LISTING_FIVE:-0}" == 1 ]]; then
                        sql+="; DELETE FROM listing_signing_single_submission_day_store_origin WHERE signing_id='sign-correct'"
                    fi ;;
                returned-signing) sql="INSERT INTO listing_signing_single_submission_day_store_origin SELECT * FROM isolated_return_sign;
                    DELETE FROM listing_transfer_first_day_store_origin WHERE submission_id='transfer-material'" ;;
                returned-transfer) sql="INSERT INTO listing_transfer_first_day_store_origin SELECT * FROM isolated_return_transfer;
                    DELETE FROM listing_signing_draft_day_store_origin WHERE draft_id='draft-open'" ;;
                draft) sql="INSERT INTO listing_signing_draft_day_store_origin SELECT * FROM isolated_open_draft;
                    UPDATE listing_viewing_appointment_day_store_origin SET attributed_store_business_id=502 WHERE appointment_id='handoff-appt-next'" ;;
                cross-store) sql="UPDATE listing_viewing_appointment_day_store_origin SET attributed_store_business_id=501 WHERE appointment_id='handoff-appt-next'" ;;
                drift) sql="UPDATE listing_viewing_appointment SET planned_ms=$before WHERE appointment_id='handoff-appt-next';
                    UPDATE listing_viewing_appointment_day_store_origin SET planned_ms=$before WHERE appointment_id='handoff-appt-next'" ;;
                *) exit 4 ;;
            esac
            sale_mysql_root bk_listing -e "START TRANSACTION; $sql; COMMIT"
            printf '%s\n' ready >"$BK_HANDOFF_REAL_CASE_BRIDGE/listing-additional-restored-$phase"
        done
        wait "$reader"
        reader=
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_signing_approval')" == 1 ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 3 ]]
        if [[ "${BK_HANDOFF_LISTING_FIVE:-0}" == 1 ]]; then
            echo 'HANDOFF_LISTING_NATIVE_FIVE_ONE_CUT_CONTRADICTIONS_AND_DRIFT_BLOCKED_OK'
        else
            echo 'HANDOFF_LISTING_NATIVE_ADDITIONAL_LEGACY_BLOCKERS_AND_POSITIVE_COLD_OK'
        fi
    else
        probe BRIDGE
    fi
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
