SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision')=16
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision' AND index_name='uk_demand_runtime_run_message' AND non_unique=0)=4
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision' AND index_name='uk_demand_runtime_task' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision' AND index_name='uk_demand_runtime_approval' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision' AND index_name='uk_demand_runtime_decision' AND non_unique=0)=2
 AND (SELECT ENGINE FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='customer_demand_runtime_revision')='InnoDB',1,0);
