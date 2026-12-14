SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
      WHERE table_schema=DATABASE() AND table_name='customer_temporary_actual_viewing_item'
        AND column_name IN ('business_count_eligible','anomaly_reason') AND is_nullable='YES') = 2
    AND (SELECT COUNT(*) FROM information_schema.columns
      WHERE table_schema=DATABASE() AND table_name='customer_temporary_actual_viewing_item'
        AND column_name='time_basis' AND character_maximum_length=40) = 1
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
      WHERE constraint_schema=DATABASE() AND table_name='customer_temporary_actual_viewing_item'
        AND constraint_name='ck_temp_viewing_count' AND constraint_type='CHECK') = 1,
    1, 0);
