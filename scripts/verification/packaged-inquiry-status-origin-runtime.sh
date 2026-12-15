verify_inquiry_status_origin() {
    sale_mysql_root bk_auth <<'SQL'
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission
WHERE permission_code IN ('customer.inquiry.write.own','customer.inquiry.read.own');
SQL
    if [[ "${BK_INQUIRY_OWNER_APPOINTMENT_PROBE:-0}" == 1 ]]; then
        sale_mysql_root bk_auth <<'SQL'
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission WHERE permission_code IN
 ('listing.viewing.appointment.write.own','listing.viewing.appointment.read.own','customer.viewing.appointment.source.own');
SQL
    fi
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted) VALUES
    (70003,'CUSTOMER','合成咨询状态买方','00000000003',401,103,0);
SQL
    inquiry_status_stage() {
        python3 "$p/packaged-inquiry-status-origin-probe.py" "$gwport" "$1" "$w/pass" | tee -a "$logs/result.log"
    }
    inquiry_status_snapshot() {
        sale_mysql_root bk_customer -e "
SELECT CONCAT_WS(':',o.inquiry_id,o.status_before,o.status_after,o.action_code,o.company_id,o.actor_user_id,
  o.responsible_broker_id,o.listing_id,o.checked_listing_version,o.ingress_body_sha256,o.signed_scope_sha256)
FROM customer_inquiry_status_origin o
JOIN customer_listing_inquiry i ON i.id=o.inquiry_id AND i.owner_user_id=o.actor_user_id AND i.broker_id=o.responsible_broker_id
  AND i.listing_id=o.listing_id AND BINARY i.checked_listing_version=BINARY o.checked_listing_version AND i.checked_at=o.checked_at
ORDER BY o.inquiry_id,o.occurred_ms"
    }
    inquiry_verification_race() {
        BK_SALE_CUSTOMER_APP_PW="$verification_customer_pw" "$java_bin" -cp "$verification_cp" \
            com.bkanent.customer.service.PackagedInquiryVerificationRace "$customerdb" "$1" | tee -a "$logs/result.log"
    }
    local profile_expected=
    profile_origin_snapshot() {
        sale_mysql_root bk_customer -e "
SELECT CONCAT_WS(':',o.profile_id,o.company_id,o.actor_user_id,o.responsible_broker_id,o.initial_identity_revision,
 o.created_ms,o.ingress_binding_sha256,o.signed_scope_sha256)
FROM customer_profile_creation_origin o JOIN customer_profile p ON p.id=o.profile_id
WHERE p.owner_user_id=o.actor_user_id AND p.broker_id=o.responsible_broker_id
ORDER BY o.profile_id"
    }
    if [[ "${BK_CUSTOMER_PROFILE_CREATION_ORIGIN_PROBE:-0}" == 1 ]]; then
        sale_mysql_root bk_auth <<'SQL'
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission WHERE permission_code='customer.create';
SQL
        [[ -z "$(profile_origin_snapshot)" ]]
        local profile_before profile_id
        profile_before="$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile')"
        inquiry_status_stage profile-create
        profile_id="$(cat "$w/created-profile-id")"
        [[ "$profile_id" =~ ^[0-9]+$ && "$profile_id" != 70003 ]]
        profile_expected="$(profile_origin_snapshot)"
        [[ "$profile_expected" =~ ^$profile_id:50:103:401:0:[0-9]+:[0-9a-f]{64}:[0-9a-f]{64}$ ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile_creation_origin WHERE profile_id=70003')" == 0 ]]
        sale_mysql_root bk_customer -e "CREATE TRIGGER fixture_profile_origin_fail BEFORE INSERT ON customer_profile_creation_origin FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated profile origin rollback'"
        inquiry_status_stage profile-create-rollback
        sale_mysql_root bk_customer -e 'DROP TRIGGER fixture_profile_origin_fail'
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile')" == "$((profile_before+1))" ]]
        [[ "$(profile_origin_snapshot)" == "$profile_expected" ]]
    fi
    inquiry_status_stage prepare
    if [[ "${BK_INQUIRY_VERIFICATION_CAS_PROBE:-0}" == 1 ]]; then
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_listing_inquiry WHERE verification_generation=1 AND validation_state="CONFIRMED"')" == 3 ]]
        ! grep -Eq '咨询复查未取得可信结果|咨询提交后复查失败' "$logs/customer.log"
        # 仅从本次新起库的私有临时配置给测试进程实际连接，不回显或复用其它环境凭据。
        local verification_customer_pw
        verification_customer_pw="$(awk '$1=="password:"{print $2;exit}' "$w/customer-db.yaml")"
        [[ "$verification_customer_pw" =~ ^[0-9a-f]{64}$ ]]
        local verification_jar="$root/customer-service/target/customer-service-1.0.0-SNAPSHOT.jar"
        mkdir -p "$w/verification-jar" "$w/verification-fixture"
        (cd "$w/verification-jar"; "$jar_bin" xf "$verification_jar" BOOT-INF/classes BOOT-INF/lib)
        local verification_cp="$w/verification-jar/BOOT-INF/classes:$w/verification-jar/BOOT-INF/lib/*:$w/verification-fixture"
        "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$verification_cp" -d "$w/verification-fixture" "$p/fixtures/PackagedInquiryVerificationRace.java"
    fi
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_status_origin')" == 0 ]]
    inquiry_status_stage warm
    # 模拟咨询已被重新核验至另一房源版后的确定性输入；状态入口不得沿用创建时旧版。
    sale_mysql_root bk_customer -e "UPDATE customer_listing_inquiry i JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id
        SET i.checked_listing_version='2',i.checked_at=DATE_ADD(i.checked_at,INTERVAL 1 SECOND)
        WHERE r.request_id='inquiry-status-origin-drift'"
    inquiry_status_stage drift
    local expected; expected="$(inquiry_status_snapshot)"
    [[ "$expected" == *":OPEN:FOLLOWING:OWNER_STATUS_UPDATE:50:103:401:"* ]]
    [[ "$expected" == *":FOLLOWING:CLOSED:OWNER_STATUS_UPDATE:50:103:401:"* ]]
    [[ "$(printf '%s\n' "$expected" | wc -l)" == 3 ]]
    [[ "$expected" =~ :OPEN:FOLLOWING:OWNER_STATUS_UPDATE:50:103:401:[0-9]+:2:[0-9a-f]{64}: ]]
    local body_digest; body_digest="$(printf '%s' '{"status": "FOLLOWING"}' | sha256sum | cut -d' ' -f1)"
    [[ "$expected" == *":$body_digest:"* ]]
    # 隔离故障注入，来源行不能写时原状态必须回滚。
    sale_mysql_root bk_customer -e "CREATE TRIGGER fixture_inquiry_status_origin_fail BEFORE INSERT ON customer_inquiry_status_origin FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated status origin rollback'"
    inquiry_status_stage rollback
    sale_mysql_root bk_customer -e 'DROP TRIGGER fixture_inquiry_status_origin_fail'
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_listing_inquiry WHERE status='OPEN'")" == 1 ]]
    [[ "$(inquiry_status_snapshot)" == "$expected" ]]
    if [[ "${BK_INQUIRY_VERIFICATION_CAS_PROBE:-0}" == 1 ]]; then
        inquiry_verification_race warm
    fi
    local recheck_expected=
    inquiry_recheck_snapshot() {
        sale_mysql_root bk_customer -e "
SELECT CONCAT_WS(':',o.inquiry_id,o.generation,o.company_id,o.actor_user_id,o.responsible_broker_id,
 o.listing_id,o.business_status,o.previous_version,o.observed_version,o.verification_request_sha256,
 o.verification_result_sha256,o.ingress_body_sha256,o.signed_scope_sha256,o.occurred_ms)
FROM customer_inquiry_verification_origin o
JOIN customer_listing_inquiry i ON i.id=o.inquiry_id AND i.verification_generation=o.generation
 AND i.validation_state='NEEDS_RECHECK' AND i.checked_at=o.previous_checked_at
 AND BINARY i.checked_listing_version=BINARY o.previous_version
JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id AND r.request_id='inquiry-verification-native-drift';"
    }
    if [[ "${BK_INQUIRY_VERIFICATION_ORIGIN_PROBE:-0}" == 1 ]]; then
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_verification_origin')" == 0 ]]
        # 只在隔离库定位首次核验与 afterCommit 二次核验之间的改版时点。两次实际 Listing RPC 都验签、读真行。
        sale_mysql_root bk_customer <<'SQL'
DELIMITER //
CREATE TRIGGER fixture_inquiry_verification_drift AFTER INSERT ON customer_inquiry_command_receipt FOR EACH ROW
BEGIN
    IF NEW.request_id='inquiry-verification-native-drift' THEN
        UPDATE bk_listing.listing_info l JOIN customer_listing_inquiry i ON l.id=i.listing_id
           SET l.version=l.version+1 WHERE i.id=NEW.inquiry_id AND l.version=1;
    END IF;
END//
DELIMITER ;
SQL
        inquiry_status_stage verification
        sale_mysql_root bk_customer -e 'DROP TRIGGER fixture_inquiry_verification_drift'
        recheck_expected="$(inquiry_recheck_snapshot)"
        [[ "$recheck_expected" =~ ^[0-9]+:1:50:103:401:[0-9]+:OPEN:1:2:[0-9a-f]{64}:[0-9a-f]{64}:[0-9a-f]{64}:[0-9a-f]{64}:[0-9]+$ ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_verification_origin')" == 1 ]]
    fi
    owner_verification_snapshot() {
        sale_mysql_root bk_customer -e "
SELECT CONCAT_WS(':',r.inquiry_id,r.generation_before,r.generation_after,r.company_id,r.actor_user_id,r.broker_id,
 r.listing_id,r.previous_version,r.confirmed_version,r.ingress_sha256,r.scope_sha256,r.listing_request_id,r.confirmed_ms)
FROM customer_inquiry_verification_receipt r
JOIN customer_listing_inquiry i ON i.id=r.inquiry_id AND i.verification_generation=r.generation_after
 AND i.validation_state='CONFIRMED' AND i.checked_listing_version=r.confirmed_version
JOIN customer_inquiry_verification_origin o ON o.inquiry_id=r.inquiry_id AND o.generation=r.generation_before;"
    }
    local owner_expected=
    if [[ "${BK_INQUIRY_OWNER_VERIFICATION_PROBE:-0}" == 1 ]]; then
        [[ "${BK_INQUIRY_VERIFICATION_ORIGIN_PROBE:-0}" == 1 ]]
        inquiry_status_stage owner-verify
        owner_expected="$(owner_verification_snapshot)"
        [[ "$owner_expected" =~ ^[0-9]+:1:2:50:103:401:[0-9]+:1:2:[0-9a-f]{64}:[0-9a-f]{64}: ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_verification_receipt')" == 1 ]]
    fi
    stop_packaged_apps
    restart_sale_mysql
    for service in auth customer listing gateway; do
        launch_packaged_app "$service"
        wait_frontend_mq_app_rpc "$service"
    done
    if [[ "${BK_CUSTOMER_PROFILE_CREATION_ORIGIN_PROBE:-0}" == 1 ]]; then
        [[ "$(profile_origin_snapshot)" == "$profile_expected" ]]
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_profile_creation_origin')" == 1 ]]
        echo CUSTOMER_PROFILE_CREATION_ORIGIN_2660_NATIVE_COLD_OK | tee -a "$logs/result.log"
    fi
    inquiry_status_stage cold
    if [[ "${BK_INQUIRY_VERIFICATION_CAS_PROBE:-0}" == 1 ]]; then
        inquiry_verification_race cold
    fi
    [[ "$(inquiry_status_snapshot)" == "$expected" ]]
    if [[ "${BK_INQUIRY_VERIFICATION_ORIGIN_PROBE:-0}" == 1 ]]; then
        if [[ "${BK_INQUIRY_OWNER_VERIFICATION_PROBE:-0}" == 1 ]]; then
            inquiry_status_stage owner-verify-cold
            [[ "$(owner_verification_snapshot)" == "$owner_expected" ]]
            [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_verification_receipt')" == 1 ]]
            echo CUSTOMER_INQUIRY_OWNER_VERIFICATION_2650_NATIVE_COLD_OK | tee -a "$logs/result.log"
        else
            [[ "$(inquiry_recheck_snapshot)" == "$recheck_expected" ]]
        fi
        [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_verification_origin')" == 1 ]]
        echo CUSTOMER_INQUIRY_VERIFICATION_ORIGIN_2640_NATIVE_COLD_OK | tee -a "$logs/result.log"
    fi
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_inquiry_status_origin')" == 3 ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_actual_viewing_trip')" == 0 ]]
    if [[ "${BK_INQUIRY_OWNER_APPOINTMENT_PROBE:-0}" == 1 ]]; then
        [[ "$(sale_mysql_root -e "
SELECT COUNT(*) FROM bk_listing.listing_viewing_appointment a
JOIN bk_customer.customer_inquiry_verification_receipt r ON r.inquiry_id=a.inquiry_id AND r.actor_user_id=a.actor_user_id
   AND r.broker_id=a.broker_id AND r.listing_id=a.listing_id AND CAST(r.confirmed_version AS UNSIGNED)=a.listing_version
WHERE a.request_id='after-real-inquiry-recheck' AND a.status='SCHEDULED'")" == 1 ]]
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 1 ]]
        echo CUSTOMER_INQUIRY_2650_TO_FORMAL_APPOINTMENT_SIGNED_COLD_OK | tee -a "$logs/result.log"
    else
        [[ "$(sale_mysql_root bk_listing -e 'SELECT COUNT(*) FROM listing_viewing_appointment')" == 0 ]]
    fi
    echo 'CUSTOMER_INQUIRY_STATUS_2610_EXACT_OWNER_ATOMIC_ROLLBACK_NATIVE_COLD_OK' | tee -a "$logs/result.log"
}
