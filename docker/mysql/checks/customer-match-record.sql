SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_match_record')=14
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_match_record' AND index_name='uk_customer_match_original' AND non_unique=0)=3
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_match_record' AND index_name='uk_customer_match_task' AND non_unique=0)=2
 AND (SELECT ENGINE FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='customer_match_record')='InnoDB',1,0);
