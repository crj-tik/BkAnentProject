SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='agent_customer_match_wait')=12
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='agent_customer_match_wait' AND index_name='uk_customer_match_wait_input' AND non_unique=0)=2
 AND (SELECT ENGINE FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='agent_customer_match_wait')='InnoDB',1,0);
