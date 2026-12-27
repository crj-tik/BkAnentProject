SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime')=7
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision')=11
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision' AND index_name='PRIMARY' AND non_unique=0)=3
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision' AND index_name='uk_demand_runtime_run' AND non_unique=0)=3
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision' AND index_name='uk_demand_runtime_task' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('customer_demand_runtime','customer_demand_runtime_revision') AND ENGINE='InnoDB')=2,1,0);
