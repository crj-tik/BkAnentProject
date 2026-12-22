-- 只核已安装的受管表物理结构，不读业务行。
WITH expected AS (
  SELECT 'listing_hr_scope_actor_lock' AS table_name, 'actor_id' AS column_order, 0 AS fk_count, 0 AS unique_count, 0 AS check_count
  UNION ALL
  SELECT 'listing_hr_scope_admission', 'kind,entry_id,actor_id,company_id,original_store,authority_digest', 0, 0, 1
  UNION ALL
  SELECT 'listing_hr_scope_reservation', 'actor_id,company_id,original_store,case_ref,version_no,target_digest,prepare_digest', 1, 1, 0
  UNION ALL
  SELECT 'listing_hr_vacant_receipt', 'case_ref,version_no,binding_digest,source_digest,approved_digest,recipient_broker,prepare_digest,effect_digest,prepared_ms', 0, 2, 0
  UNION ALL
  SELECT 'listing_hr_application_origin', 'application_id,listing_id,submitted_version,company_id,original_store,actor_user_id,broker_id,command_digest,ingress_digest,authority_digest,listing_origin,facts_digest', 1, 0, 1
  UNION ALL
  SELECT 'listing_hr_appointment_handler', 'appointment_id,listing_id,case_ref,version_no,target_digest,source_digest,original_actor,original_broker,next_actor,next_broker,original_store,prepared_id,effect_id', 1, 0, 1
  UNION ALL
  SELECT 'listing_hr_collaboration_buyer_handler', 'collaboration_id,listing_id,case_ref,version_no,target_digest,source_digest,company_id,original_store,original_actor,original_broker,next_actor,next_broker,deadline_ms,prepared_id,effect_id,original_request_digest,manifest_digest', 1, 0, 1
  UNION ALL
  SELECT 'listing_hr_collaboration_buyer_decision', 'collaboration_id,case_ref,version_no,effect_id,actual_actor,actual_broker,profile_id,attestation_id,identity_revision,request_id,confirmed_ms,scope_digest', 1, 1, 0
  UNION ALL
  SELECT 'listing_hr_collaboration_registration_buyer', 'signing_id,collaboration_id,listing_id,actual_buyer,actual_broker,case_ref,version_no,effect_id,confirmation_digest', 2, 1, 0
  UNION ALL
  SELECT 'listing_hr_collaboration_side', 'collaboration_id,collaboration_version,side_name,actor_user_id,broker_id,company_id,original_store,confirmed_ms,party_digest,command_key,ingress_digest,authority_digest,pair_digest', 1, 0, 1
  UNION ALL
  SELECT 'listing_hr_completed_trade_receipt', 'local_ref,listing_id,case_ref,version_no,target_digest,source_ref,source_version,prepared_id,effect_id', 1, 3, 1
  UNION ALL
  SELECT 'listing_hr_domain_effect', 'case_ref,version_no,target_digest,domain_effect', 0, 1, 0
  UNION ALL
  SELECT 'listing_hr_domain_effect_item', 'domain_effect,member_key', 1, 0, 0
  UNION ALL
  SELECT 'listing_hr_domain_prepare', 'case_ref,version_no,target_digest,domain_prepared', 0, 1, 0
  UNION ALL
  SELECT 'listing_hr_domain_prepare_item', 'domain_prepared,member_key', 1, 0, 0
  UNION ALL
  SELECT 'listing_hr_signing_followup', 'signing_id,listing_id,case_ref,version_no,target_digest,source_digest,company_id,original_store,original_actor,next_actor,next_broker,prepared_id,effect_id', 1, 0, 1
  UNION ALL
  SELECT 'listing_hr_registered_property_handler', 'property_ref,listing_id,case_ref,version_no,target_digest,source_version,original_actor,original_store,next_actor,next_broker,prepared_id,effect_id', 1, 1, 1
  UNION ALL
  SELECT 'listing_hr_returned_signing_handler', 'signing_id,listing_id,case_ref,version_no,target_digest,company_id,original_store,original_actor,original_broker,next_actor,next_broker,source_digest,prepared_id,effect_id', 0, 0, 0
  UNION ALL
  SELECT 'listing_hr_returned_signing_continuation', 'event_id,signing_id,case_ref,version_no,effect_id,actual_actor,actual_broker', 0, 0, 0
  UNION ALL
  SELECT 'listing_hr_transfer_handler', 'signing_id,listing_id,case_ref,version_no,target_digest,effect_id,source_digest,prepared_id,company_id,original_store_id,original_actor,original_broker,next_actor,next_broker,approval_id,hold_id,registration_revision,return_id,prior_submission_id,prior_evidence_revision,prior_material_digest', 3, 0, 1
  UNION ALL
  SELECT 'listing_hr_transfer_continuation', 'submission_id,signing_id,case_ref,version_no,effect_id,actual_actor,actual_broker', 2, 0, 1
  UNION ALL
  SELECT 'listing_hr_temporary_appointment_origin', 'appointment_id,listing_id,listing_version,company_id,original_store,actor_user_id,broker_id,customer_request,customer_digest,authorization_digest,ingress_digest,listing_origin', 1, 0, 0
  UNION ALL
  SELECT 'listing_hr_temporary_appointment_handler', 'appointment_id,listing_id,case_ref,version_no,target_digest,source_digest,original_actor,original_broker,next_actor,next_broker,original_store,prepared_id,effect_id', 1, 0, 0
  UNION ALL
  SELECT 'listing_hr_unsigned_signing_handler', 'draft_id,listing_id,case_ref,version_no,target_digest,company_id,original_store,original_actor,original_broker,next_actor,next_broker,source_digest,prepared_id,effect_id', 0, 0, 0
  UNION ALL
  SELECT 'listing_hr_unsigned_signing_submission', 'signing_id,draft_id,listing_id,initial_hold_id,case_ref,version_no,effect_id,original_actor,original_broker,actual_actor,actual_broker,company_id,original_store,receipt_digest', 0, 1, 0
), actual_columns AS (
  SELECT table_name,GROUP_CONCAT(column_name ORDER BY ordinal_position SEPARATOR ',') AS column_order
  FROM information_schema.columns WHERE table_schema=DATABASE() GROUP BY table_name
), actual_keys AS (
  SELECT table_name,SUM(constraint_type='PRIMARY KEY') AS primary_count,
    SUM(constraint_type='FOREIGN KEY') AS fk_count,SUM(constraint_type='UNIQUE') AS unique_count,
    SUM(constraint_type='CHECK' AND enforced='YES') AS check_count
  FROM information_schema.table_constraints WHERE table_schema=DATABASE() GROUP BY table_name
)
SELECT COUNT(*)=25 AND SUM(CASE WHEN t.engine='InnoDB'
  AND BINARY c.column_order=BINARY e.column_order AND k.primary_count=1 AND k.fk_count=e.fk_count
  AND k.unique_count=e.unique_count AND k.check_count=e.check_count THEN 1 ELSE 0 END)=25 AS migration_ok
FROM expected e
LEFT JOIN information_schema.tables t ON t.table_name=e.table_name AND t.table_schema=DATABASE()
LEFT JOIN actual_columns c ON c.table_name=e.table_name
LEFT JOIN actual_keys k ON k.table_name=e.table_name;
