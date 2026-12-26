SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
  AND table_name='auth_hr_review_command'
  AND column_name IN ('case_ref','version_no','target_digest','request_id','original_request_digest','accept_digest',
      'reviewer_id','reviewer_department','reviewer_revision','reviewer_epoch','reviewer_catalog','reviewer_scope_digest','recipient_id',
      'recipient_broker','recipient_revision','recipient_epoch','recipient_catalog','original_deadline','recorded_epoch','original_listing_read','command_digest'))=21
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
  AND table_name='auth_hr_review_command' AND index_name='PRIMARY')=2,1,0);
