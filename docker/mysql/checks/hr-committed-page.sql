SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_committed_scope')=17
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_committed_page')=10
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_committed_member')=7
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='hr_committed_scope' AND referenced_table_name='hr_final_prepare_scope')=2
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='hr_committed_page' AND referenced_table_name IS NOT NULL)=6
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='hr_committed_member' AND referenced_table_name='hr_committed_page')=4,1,0);
