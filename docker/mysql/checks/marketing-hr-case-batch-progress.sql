SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
   AND table_name='marketing_hr_case_batch_progress'
   AND column_name IN ('case_ref','version_no','domain_name','effect_name','page_sequence','family_name','page_offset','page_digest','approval_digest','receipt_id','partial_ref','request_evidence','domain_evidence','verified_epoch'))=14
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
   AND table_name='marketing_hr_case_batch_progress' AND index_name='PRIMARY')=5
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
   AND table_name='marketing_hr_case_batch_progress' AND referenced_table_name='marketing_hr_case_version')=2,1,0);
