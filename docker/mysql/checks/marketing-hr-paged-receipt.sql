SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='marketing_hr_paged_resource')=9
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='marketing_hr_paged_member')=7
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='marketing_hr_paged_member'
 AND referenced_table_name='marketing_hr_paged_resource')=4
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='marketing_hr_paged_member'
 AND referenced_table_name='hr_local_partial_member')=3,1,0);
