SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='agent_customer_match_revision_input')=10
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='agent_customer_match_revision_input' AND index_name='PRIMARY' AND column_name='run_id' AND non_unique=0)=1
 AND (SELECT ENGINE FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='agent_customer_match_revision_input')='InnoDB',1,0);
