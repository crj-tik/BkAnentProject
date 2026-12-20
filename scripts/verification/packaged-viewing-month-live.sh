# 只用于本轮原生隔离：明确准备过往合成输入，不伪称为生产、补写现有业务或开放默认角色。
verify_month_live() {
    local occurred old_month before snapshot after name
    read -r occurred old_month < <(python3 - <<'PY'
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo
now=datetime.now(ZoneInfo('Asia/Shanghai'))
when=(now.replace(day=1,hour=12,minute=0,second=0,microsecond=0)-timedelta(days=1)).replace(day=12)
print(round(when.timestamp()*1000),when.strftime('%Y-%m'))
PY
)
    [[ "$occurred" =~ ^[0-9]{13}$ && "$old_month" =~ ^[0-9]{4}-[0-9]{2}$ ]]
    before=$((occurred-86400000))
    sale_mysql_root bk_auth <<SQL
START TRANSACTION;
SELECT lock_id FROM auth_authorization_writer_lock WHERE lock_id=1 FOR UPDATE;
DELETE FROM auth_org_membership WHERE user_id=103 AND org_id=81;
INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from)
VALUES(66801,103,881,1,'ACTIVE',FROM_UNIXTIME($before/1000));
INSERT INTO auth_authorization_audit(audit_id,actor_id,actor_revision,action,target_type,target_id,event_id)
VALUES('a7-old-open-audit',101,1,'ORG_MEMBER_ADDED','USER',103,'a7-old-open'),
      ('a7-old-broker-audit',101,1,'BROKER_IDENTITY_ASSIGNED','BROKER',401,'a7-old-broker');
INSERT INTO auth_work_store_membership_event(membership_id,event_slot,action_code,user_id,company_id,store_org_id,store_business_id,
 store_org_revision,valid_from,planned_until,event_at,operator_user_id,auth_event_id)
SELECT m.id,'OPEN','ADD_EFFECTIVE',m.user_id,50,o.id,o.store_business_id,o.revision,m.valid_from,NULL,m.valid_from,101,'a7-old-open'
FROM auth_org_membership m JOIN auth_org_unit o ON m.org_id=o.id WHERE m.id=66801;
INSERT INTO auth_broker_identity_history(event_id,subject_user_id,subject_company_id,operator_user_id,operator_revision,
 action_code,broker_before,broker_after,revision_before,revision_after,effective_at)
VALUES('a7-old-broker',103,50,101,1,'ASSIGN',NULL,401,1,2,FROM_UNIXTIME($before/1000));
COMMIT;
SQL
    sale_mysql_root bk_customer <<SQL
INSERT INTO customer_temporary_buyer_person(contact_lookup_key) VALUES(UNHEX(REPEAT('c7',32)));
INSERT INTO customer_temporary_buyer_owner(buyer_ref,contact_lookup_key,owner_user_id,broker_id,verified_ms)
VALUES('b228504e-1177-4e90-bfbf-7f49d9baf831',UNHEX(REPEAT('c7',32)),103,401,$before);
SQL
    sale_mysql_root bk_listing <<SQL
INSERT INTO listing_info(id,broker_id,owner_user_id,owner_customer_id,title,address,community_name,district_code,layout,area,total_price,
 asking_price_yuan,status,version,created_at,updated_at,deleted)
VALUES(66802,401,103,70001,'合成早期在售','合成测试地址','合成小区','440106','3室2厅',120,1100000,1100000,'ON_SALE',1,
 FROM_UNIXTIME($before/1000),FROM_UNIXTIME($before/1000),0);
SQL
    month_live_snapshot() {
        sale_mysql_root bk_customer -e "SELECT CONCAT_WS(':',p.report_version,p.report_stage,p.business_month,p.source_case_id,p.approval_revision,
                      p.eligible_trips,p.eligible_listings,p.anomaly_listings,p.unclassified_listings,p.calculated_ms,d.signed_evidence_digest)
            FROM customer_viewing_history_month_report_version p JOIN customer_viewing_history_decision d
              ON p.source_case_id=d.case_id AND p.approval_revision=d.revision_no
            WHERE p.company_id=50 AND p.actor_id=103 AND p.broker_id=401 AND p.business_month='$old_month' AND d.verdict='APPROVE'
            ORDER BY p.report_version";
    }
    python3 "$p/packaged-viewing-month-live.py" "$gwport" "$w/pass" "$w/month-live.json" warm "$occurred" "$old_month" | tee -a "$logs/result.log"
    snapshot="$(month_live_snapshot)"
    [[ "$(printf '%s\n' "$snapshot" | wc -l)" == 2 && "$snapshot" == *"1:BEFORE:$old_month:"* && "$snapshot" == *"2:AFTER:$old_month:"* ]]
    [[ "$(sale_mysql_root bk_customer -e "SELECT COUNT(*) FROM customer_temporary_actual_viewing_trip WHERE request_id='a7-live-current-original'")" == 1 ]]
    stop_packaged_apps
    restart_sale_mysql >> "$logs/result.log"
    app_stage=-historical-month-cold
    for name in "${app_names[@]}"; do launch_packaged_app "$name"; wait_frontend_mq_app_rpc "$name"; done
    python3 "$p/packaged-viewing-month-live.py" "$gwport" "$w/pass" "$w/month-live.json" cold "$occurred" "$old_month" | tee -a "$logs/result.log"
    after="$(month_live_snapshot)"; [[ "$after" == "$snapshot" ]]
    [[ "$(sale_mysql_root bk_customer -e 'SELECT COUNT(*) FROM customer_viewing_history_month_report_version')" == 2 ]]
    stop_packaged_apps
    echo 'VIEWING_HISTORY_FULL_NATIVE_REAL_AUTH_LISTING_COLD_VERSION_VERIFIED' | tee -a "$logs/result.log"
}
