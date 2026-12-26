SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_final_prepare_scope')=18
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='hr_final_prepare_page')=10
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='hr_final_prepare_scope' AND referenced_table_name IS NOT NULL)=2
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='hr_final_prepare_page' AND referenced_table_name IS NOT NULL)=6,1,0);
