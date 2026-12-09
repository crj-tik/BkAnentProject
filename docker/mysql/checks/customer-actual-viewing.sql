SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables
      WHERE table_schema=DATABASE() AND table_name IN ('customer_actual_viewing_trip','customer_actual_viewing_item')) = 2
    AND (SELECT COUNT(*) FROM information_schema.statistics
      WHERE table_schema=DATABASE() AND table_name='customer_actual_viewing_trip'
        AND index_name='uk_actual_viewing_request' AND non_unique=0) = 2
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage
      WHERE constraint_schema=DATABASE() AND constraint_name IN ('fk_actual_viewing_buyer','fk_actual_viewing_trip')
        AND referenced_table_name IS NOT NULL) = 2, 1, 0);
