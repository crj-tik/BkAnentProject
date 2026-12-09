SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name='marketing_derivative_draft_restoration' AND engine='InnoDB' AND table_collation='utf8mb4_bin')
    AND (SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
        AND table_name='marketing_derivative_draft_restoration'
        AND (constraint_type='PRIMARY KEY' OR (constraint_type='FOREIGN KEY' AND constraint_name
            IN ('fk_deriv_restore_result','fk_deriv_restore_original','fk_deriv_restore_revocation'))
            OR (constraint_type='CHECK' AND enforced='YES' AND constraint_name='ck_deriv_restore_distinct'))) = 5,
    1, 0);
