SELECT (
    (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema=DATABASE() AND table_name='listing_viewing_appointment_day_store_origin'
       AND is_nullable='NO' AND column_name IN ('appointment_id','listing_id','listing_version','inquiry_id','planned_ms',
          'command_id','command_digest','customer_evidence_digest','business_date','company_id','actor_user_id','broker_id',
          'attributed_membership_id','attributed_store_org_id','attributed_store_business_id','attributed_mapping_version',
          'current_membership_id','current_store_org_id','current_store_business_id','current_mapping_version',
          'operation_digest','ingress_body_hash','receipt_digest','verified_at_epoch'))=24
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=DATABASE()
       AND table_name='listing_viewing_appointment_day_store_origin' AND constraint_name IN
       ('PRIMARY','fk_listing_viewing_appt_day_origin','chk_listing_viewing_appt_day_origin'))=3
);
