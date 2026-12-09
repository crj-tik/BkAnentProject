SELECT IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='bk_customer'
    AND table_name IN ('customer_temporary_actual_viewing_trip','customer_temporary_actual_viewing_item'))=2
  AND (SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema='bk_customer'
    AND constraint_name IN ('fk_temp_viewing_owner','fk_temp_viewing_trip'))=2
  AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='bk_customer'
    AND table_name='customer_temporary_actual_viewing_trip' AND index_name='uk_temp_viewing_request' AND non_unique=0)=2, 1, 0);
