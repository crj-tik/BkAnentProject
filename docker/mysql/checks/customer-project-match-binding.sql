SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='customer_project_match_binding' AND is_nullable='NO')=5
 AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='customer_project_match_binding' AND referenced_table_name='customer_match_record' AND referenced_column_name='record_id')=1
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='customer_project_match_binding' AND index_name='ix_project_match_relation')=2
 AND (SELECT ENGINE FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='customer_project_match_binding')='InnoDB',1,0);
