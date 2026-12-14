SELECT IF(
    (SELECT COUNT(*) FROM information_schema.columns
      WHERE table_schema=DATABASE() AND table_name='customer_actual_viewing_item'
        AND column_name IN ('time_basis','anomaly_reason') AND is_nullable='YES') = 2
    AND (SELECT COUNT(*) FROM information_schema.table_constraints
      WHERE constraint_schema=DATABASE() AND table_name='customer_actual_viewing_item'
        AND constraint_name='ck_formal_viewing_time_basis' AND constraint_type='CHECK') = 1,
    1, 0);
