SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='studio_customer_demand_closure')=15
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='studio_customer_demand_closure' AND index_name='PRIMARY' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='studio_customer_demand_closure' AND index_name='uk_studio_demand_closure_request' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='studio_customer_demand_closure' AND index_name='uk_studio_demand_closure_sequence' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='studio_customer_demand_closure' AND ENGINE='InnoDB')=1,1,0);
