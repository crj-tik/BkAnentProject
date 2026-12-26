SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_hr_committed_resource')=11
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_hr_committed_resource' AND index_name='PRIMARY')=4
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='customer_hr_committed_resource' AND referenced_table_name IS NOT NULL)=6,1,0);
