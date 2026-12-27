SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_demand_revision')=10
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_demand_revision' AND index_name='PRIMARY' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_demand_current')=2
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='customer_demand_current' AND referenced_table_name='customer_demand_revision')=2
 AND (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('customer_demand_revision','customer_demand_current') AND ENGINE='InnoDB')=2,1,0);
