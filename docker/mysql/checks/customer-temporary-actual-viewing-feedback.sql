SELECT IF(
    (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
      AND table_name='customer_temporary_actual_viewing_feedback' AND non_unique=0
      AND index_name IN ('uk_temp_actual_feedback_version','uk_temp_actual_feedback_request'))=5
    AND (SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE()
      AND table_name='customer_temporary_actual_viewing_feedback' AND constraint_name='fk_temp_actual_feedback_item'
      AND referenced_table_name='customer_temporary_actual_viewing_item')=2,
    1, 0);
