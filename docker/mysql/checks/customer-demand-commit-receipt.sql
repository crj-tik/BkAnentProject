SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_demand_commit_receipt')=17
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_commit_receipt' AND index_name='PRIMARY' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_commit_receipt' AND index_name='uk_demand_commit_runtime' AND non_unique=0)=3
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='customer_demand_commit_receipt' AND referenced_table_name='customer_demand_runtime_revision')=3
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='customer_demand_commit_receipt' AND referenced_table_name='customer_demand_revision')=2
 AND (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='customer_demand_commit_receipt' AND ENGINE='InnoDB')=1,1,0);
