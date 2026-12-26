SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='marketing_hr_case_committed_progress')=14
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='marketing_hr_case_committed_progress'
 AND referenced_table_name='marketing_hr_case_version')=2,1,0);
