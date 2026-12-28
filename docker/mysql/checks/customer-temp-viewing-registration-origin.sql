SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
 AND table_name='customer_temporary_viewing_registration_origin')=12
 AND EXISTS(SELECT 1 FROM information_schema.table_constraints WHERE table_schema=DATABASE()
 AND table_name='customer_temporary_viewing_registration_origin' AND constraint_name='fk_temp_view_registration_origin_item')
 AND EXISTS(SELECT 1 FROM information_schema.table_constraints WHERE table_schema=DATABASE()
 AND table_name='customer_temporary_viewing_registration_origin' AND constraint_type='PRIMARY KEY'),1,0);
