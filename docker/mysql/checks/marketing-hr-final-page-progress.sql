SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='marketing_hr_case_final_progress')=16
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='marketing_hr_case_final_progress' AND index_name='PRIMARY')=4
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='marketing_hr_case_final_progress' AND referenced_table_name='marketing_hr_case_batch_progress')=5,1,0);
