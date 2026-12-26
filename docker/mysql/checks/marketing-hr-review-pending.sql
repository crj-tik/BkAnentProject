SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
  AND table_name='marketing_hr_case_review_pending'
  AND column_name IN ('case_ref','version_no','target_digest','request_id','actor_id','recipient_accept_digest','command_digest',
      'command_recorded','command_deadline','receipt_issued','receipt_expires','receipt_key_id','receipt_signature','status','invalidated_reason','withdrawn_permission','invalidation_request','invalidation_evidence'))=18
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
      AND table_name='marketing_hr_case_review_pending' AND referenced_table_name='marketing_hr_case_version')=2,1,0);
