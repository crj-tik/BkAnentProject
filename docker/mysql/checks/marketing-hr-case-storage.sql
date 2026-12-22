-- 只核已安装的受管表物理结构，不读业务行。
WITH expected AS (
  SELECT 'marketing_hr_handoff_request' AS table_name, 'caller,external_request_id,case_ref,body_digest,reason_digest,company_id,kind,outgoing_user_id,proposed_receiver_user_id,case_state,registered_ms' AS column_order, 0 AS fk_count, 1 AS unique_count, 1 AS check_count
  UNION ALL
  SELECT 'marketing_hr_handoff_nonce', 'caller,key_id,nonce_digest,expires_epoch', 0, 0, 1
  UNION ALL
  SELECT 'marketing_hr_case_version', 'case_ref,version_no,original_store_id,manifest_digest,manifest,phase', 1, 0, 1
  UNION ALL
  SELECT 'marketing_hr_case_user_action', 'case_ref,version_no,action_name,actor_id,request_id,action_digest,auth_wire', 1, 1, 1
  UNION ALL
  SELECT 'marketing_hr_case_domain_receipt', 'case_ref,version_no,domain_name,effect_name,receipt_id', 1, 1, 1
  UNION ALL
  SELECT 'marketing_hr_image_batch_origin', 'batch_id,company_id,original_store,author_user,author_broker,ingress_digest,scope_digest', 0, 0, 1
  UNION ALL
  SELECT 'marketing_hr_image_origin', 'image_uuid,kind,producer_ref,company_id,original_store,author_user,author_broker,base_hash,ingress_digest,scope_digest,source_digest', 0, 0, 1
  UNION ALL
  SELECT 'marketing_hr_trade_draft_handler', 'old_draft_id,old_revision,case_ref,case_version,manifest_digest,target_digest,company_id,original_store,outgoing_user_id,receiver_user_id,receiver_broker_id,domain_receipt', 1, 0, 1
  UNION ALL
  SELECT 'marketing_hr_trade_draft_continuation', 'old_draft_id,old_revision,case_ref,case_version,successor_draft_id,successor_revision,actor_id,request_hash', 2, 1, 1
  UNION ALL
  SELECT 'marketing_hr_private_import_origin', 'image_uuid,company_id,original_store_id,original_author_id,original_broker_id,submitted_digest,sanitized_digest,ingress_digest,signed_scope_digest', 1, 1, 1
  UNION ALL
  SELECT 'marketing_hr_private_import_manager', 'image_uuid,case_ref,case_version,target_digest,domain_receipt,manager_user_id,manager_broker_id,company_id,original_store,author_user_id,private_hash', 1, 0, 1
  UNION ALL
  SELECT 'marketing_hr_private_import_prepare', 'image_uuid,case_ref,case_version,target_digest,source_version,manager_user_id,manager_broker_id,prepared_receipt,effect_receipt', 2, 0, 1
  UNION ALL
  SELECT 'marketing_hr_direct_source_responsibility', 'image_uuid,publication_id,case_ref,case_version,target_digest,source_version,parent_hash,company_id,original_store,author_user,manager_user,manager_broker,prepared_receipt,effect_receipt,source_kind,source_revision', 1, 0, 2
  UNION ALL
  SELECT 'marketing_hr_direct_source_decision', 'decision_id,image_uuid,publication_id,effect_receipt,decided_by', 2, 0, 0
  UNION ALL
  SELECT 'marketing_hr_workflow_save_origin', 'task_id,run_id,request_id,author_user_id,author_broker_id,company_id,store_org_id,listing_id,initial_request_digest,initial_authority_digest,continuation_id,continuation_digest,result_message_id,content_id,revision_no,content_hash,finish_authority_digest', 3, 1, 2
  UNION ALL
  SELECT 'marketing_hr_workflow_review_origin', 'review_task_id,step_kind,save_task_id,content_id,revision_no,content_hash,original_actor,company_id,original_store,original_broker,request_message_id,receipt_message_id,request_digest,receipt_digest,authority_digest,approval_id,decision_approval_id,original_deadline,recorded_at', 4, 1, 2
  UNION ALL
  SELECT 'marketing_hr_workflow_save_handler', 'content_id,revision_no,case_ref,case_version,target_digest,source_version,author_user_id,receiver_user_id,receiver_broker_id,original_store,prepared_receipt,effective_receipt', 2, 1, 1
  UNION ALL
  SELECT 'marketing_hr_mixed_claim', 'case_ref,version_no,target_digest,source_digest,image_uuid,content_id,direct_uuid,direct_prepare,direct_effect,image_prepare,draft_prepare,domain_prepare,image_effect,draft_effect,domain_effect', 1, 0, 2
  UNION ALL
  SELECT 'marketing_hr_bundle_claim', 'case_ref,version_no,target_digest,source_digest,approved_digest,domain_prepare,domain_effect', 1, 2, 0
  UNION ALL
  SELECT 'marketing_hr_bundle_member', 'case_ref,version_no,member_kind,member_id,member_version,member_prepare,member_effect', 1, 2, 1
  UNION ALL
  SELECT 'marketing_hr_private_scope_fence', 'actor_id,case_ref,version_no,target_digest', 1, 0, 1
), actual_columns AS (
  SELECT table_name,GROUP_CONCAT(column_name ORDER BY ordinal_position SEPARATOR ',') AS column_order
  FROM information_schema.columns WHERE table_schema=DATABASE() GROUP BY table_name
), actual_keys AS (
  SELECT table_name,SUM(constraint_type='PRIMARY KEY') AS primary_count,
    SUM(constraint_type='FOREIGN KEY') AS fk_count,SUM(constraint_type='UNIQUE') AS unique_count,
    SUM(constraint_type='CHECK' AND enforced='YES') AS check_count
  FROM information_schema.table_constraints WHERE table_schema=DATABASE() GROUP BY table_name
)
SELECT COUNT(*)=21 AND SUM(CASE WHEN t.engine='InnoDB'
  AND BINARY c.column_order=BINARY e.column_order AND k.primary_count=1 AND k.fk_count=e.fk_count
  AND k.unique_count=e.unique_count AND k.check_count=e.check_count THEN 1 ELSE 0 END)=21 AS migration_ok
FROM expected e
LEFT JOIN information_schema.tables t ON t.table_name=e.table_name AND t.table_schema=DATABASE()
LEFT JOIN actual_columns c ON c.table_name=e.table_name
LEFT JOIN actual_keys k ON k.table_name=e.table_name;
