-- 合成一个仍可接的本人未来正式预约。另有旧过期、真实取消与待测旧未来。
SET @future=(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))+86400)*1000;
SET @past=109000;
SET @digest=REPEAT('44',32);
INSERT INTO listing_viewing_appointment(appointment_id,listing_id,listing_version,inquiry_id,buyer_id,
    actor_user_id,broker_id,request_id,request_hash,planned_ms,created_ms,status) VALUES
    ('handoff-appt-next',91101,5,551,8001,123,41,'handoff-appt-new',UNHEX(@digest),@future,15,'SCHEDULED'),
    ('handoff-appt-expired',91101,5,551,8001,123,41,'handoff-appt-past',UNHEX(@digest),@past,10,'SCHEDULED'),
    ('handoff-appt-cancel',91101,5,551,8001,123,41,'handoff-appt-closed',UNHEX(@digest),@future,12,'CANCELLED');
INSERT INTO listing_viewing_appointment_cancellation(cancellation_id,source_type,appointment_id,listing_id,
    actor_user_id,broker_id,request_id,request_hash,reason,cancelled_ms) VALUES
    ('handoff-appt-cancel-event','FORMAL','handoff-appt-cancel',91101,123,41,'formal-cancel-act',UNHEX(@digest),'合成自取消',40);
INSERT INTO listing_viewing_appointment_day_store_origin
(appointment_id,listing_id,listing_version,inquiry_id,planned_ms,command_id,command_digest,customer_evidence_digest,business_date,
company_id,actor_user_id,broker_id,attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
VALUES ('handoff-appt-next',91101,5,551,@future,'handoff-appt-new',@digest,REPEAT('55',32),'2026-12-15',101,123,41,
        71,881,1881,9,72,882,1882,4,REPEAT('66',32),REPEAT('77',32),REPEAT('88',32),100);
