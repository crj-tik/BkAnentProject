SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name='marketing_derivative_parent_binding' AND engine='InnoDB' AND table_collation='utf8mb4_bin')
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_derivative_parent_binding'
        AND (constraint_type='PRIMARY KEY' OR (constraint_type='FOREIGN KEY'
            AND constraint_name IN ('fk_deriv_parent_application', 'fk_deriv_parent_publication', 'fk_deriv_parent_grant'))))=4,
    1, 0);
