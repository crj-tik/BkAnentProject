SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
  AND table_name='hr_local_source_task' AND column_name IN ('capture_id','case_ref','version_no','target_digest','user_request','command_digest',
    'attempt_id','domain_name','mode_name','status','source_root','page_count','failure_code','created_epoch','updated_epoch'))=15
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='hr_local_source_task'
  AND index_name='PRIMARY' AND column_name='capture_id')=1,1,0);
